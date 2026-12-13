package com.ocriscv.display;

import com.ocriscv.OcRiscVMod;

import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import cpw.mods.fml.relauncher.Side;
import io.netty.buffer.ByteBuf;

/**
 * Server-to-client packet delivering one MTU-bounded (&lt;= 24 KiB) chunk of a Stream V3
 * Deflate-compressed frame for a {@link TileEntityScreenT4}.
 *
 * <p>
 * Dedicated-server safe: contains zero {@code net.minecraft.client.*} or {@code org.lwjgl.*}
 * references. Strictly validates all header bounds before allocating payload bytes in
 * {@link #fromBytes(ByteBuf)}.
 */
public class PacketScreenT4StreamChunk implements IMessage {

    public static final byte FLAG_KEYFRAME = 0x01;
    public static final byte FLAG_LOSSY = 0x02;
    public static final byte FLAG_END_OF_FRAME = 0x04;
    public static final byte FLAG_CODEC_H264 = 0x10;

    /** Fixed header byte count: 3*4 (xyz) + 4 (epoch) + 4 (seq) + 4*2 (w,h,idx,cnt) + 1 (flags) + 4 (len). */
    public static final int HEADER_BYTES = 33;

    private int x;
    private int y;
    private int z;
    private int streamEpoch;
    private int frameSeq;
    private int width;
    private int height;
    private int chunkIdx;
    private int chunkCount;
    private byte flags;
    private byte[] payload;
    private boolean valid;

    public PacketScreenT4StreamChunk() {
        this.payload = new byte[0];
        this.valid = false;
    }

    public PacketScreenT4StreamChunk(int x, int y, int z, int streamEpoch, int frameSeq, int width, int height,
        int chunkIdx, int chunkCount, byte flags, byte[] payload) {
        this.x = x;
        this.y = y;
        this.z = z;
        this.streamEpoch = streamEpoch;
        this.frameSeq = frameSeq;
        this.width = width;
        this.height = height;
        this.chunkIdx = chunkIdx;
        this.chunkCount = chunkCount;
        this.flags = flags;
        this.payload = (payload != null) ? payload : new byte[0];
        this.valid = isHeaderAndPayloadValid(width, height, chunkIdx, chunkCount, this.payload.length);
    }

    private static boolean isHeaderAndPayloadValid(int width, int height, int chunkIdx, int chunkCount,
        int payloadLen) {
        return ScreenT4Buffer.isValidResolution(width, height) && chunkCount >= 1
            && chunkCount <= ScreenT4StreamCodec.MAX_CHUNKS_PER_FRAME
            && chunkIdx >= 0
            && chunkIdx < chunkCount
            && payloadLen > 0
            && payloadLen <= ScreenT4StreamCodec.MAX_CHUNK_PAYLOAD_BYTES;
    }

    public int getX() {
        return x;
    }

    public int getY() {
        return y;
    }

    public int getZ() {
        return z;
    }

    public int getStreamEpoch() {
        return streamEpoch;
    }

    public int getFrameSeq() {
        return frameSeq;
    }

    public int getWidth() {
        return width;
    }

    public int getHeight() {
        return height;
    }

    public int getChunkIdx() {
        return chunkIdx;
    }

    public int getChunkCount() {
        return chunkCount;
    }

    public byte getFlags() {
        return flags;
    }

    public boolean isKeyframe() {
        return (flags & FLAG_KEYFRAME) != 0;
    }

    public boolean isLossy() {
        return (flags & FLAG_LOSSY) != 0;
    }

    public boolean isEndOfFrame() {
        return (flags & FLAG_END_OF_FRAME) != 0;
    }

    public boolean isH264() {
        return (flags & FLAG_CODEC_H264) != 0;
    }

    public byte[] getPayload() {
        return payload;
    }

    public boolean isValid() {
        return valid;
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        this.valid = false;
        this.payload = new byte[0];
        if (buf == null || buf.readableBytes() < HEADER_BYTES) {
            return;
        }
        this.x = buf.readInt();
        this.y = buf.readInt();
        this.z = buf.readInt();
        this.streamEpoch = buf.readInt();
        this.frameSeq = buf.readInt();
        this.width = buf.readShort() & 0xFFFF;
        this.height = buf.readShort() & 0xFFFF;
        this.chunkIdx = buf.readShort() & 0xFFFF;
        this.chunkCount = buf.readShort() & 0xFFFF;
        this.flags = buf.readByte();
        int payloadLen = buf.readInt();

        // Anti-DoS bounds validation strictly BEFORE allocating byte[payloadLen].
        if (payloadLen <= 0 || payloadLen > ScreenT4StreamCodec.MAX_CHUNK_PAYLOAD_BYTES
            || payloadLen > buf.readableBytes()) {
            return;
        }
        if (!isHeaderAndPayloadValid(this.width, this.height, this.chunkIdx, this.chunkCount, payloadLen)) {
            return;
        }
        byte[] data = new byte[payloadLen];
        buf.readBytes(data);
        this.payload = data;
        this.valid = true;
    }

    @Override
    public void toBytes(ByteBuf buf) {
        buf.writeInt(this.x);
        buf.writeInt(this.y);
        buf.writeInt(this.z);
        buf.writeInt(this.streamEpoch);
        buf.writeInt(this.frameSeq);
        buf.writeShort(this.width & 0xFFFF);
        buf.writeShort(this.height & 0xFFFF);
        buf.writeShort(this.chunkIdx & 0xFFFF);
        buf.writeShort(this.chunkCount & 0xFFFF);
        buf.writeByte(this.flags);
        byte[] safe = (this.payload != null) ? this.payload : new byte[0];
        if (safe.length > ScreenT4StreamCodec.MAX_CHUNK_PAYLOAD_BYTES) {
            buf.writeInt(0);
            return;
        }
        buf.writeInt(safe.length);
        if (safe.length > 0) {
            buf.writeBytes(safe);
        }
    }

    public static final class Handler implements IMessageHandler<PacketScreenT4StreamChunk, IMessage> {

        @Override
        public IMessage onMessage(PacketScreenT4StreamChunk message, MessageContext ctx) {
            if (ctx != null && ctx.side == Side.CLIENT
                && message != null
                && message.valid
                && message.payload != null
                && message.payload.length > 0
                && OcRiscVMod.proxy != null) {
                OcRiscVMod.proxy.handleScreenT4StreamChunk(
                    message.x,
                    message.y,
                    message.z,
                    message.streamEpoch,
                    message.frameSeq,
                    message.width,
                    message.height,
                    message.chunkIdx,
                    message.chunkCount,
                    message.flags,
                    message.payload);
            }
            return null;
        }
    }
}
