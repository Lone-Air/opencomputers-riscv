package com.ocriscv.terminal;

import com.ocriscv.OcRiscVMod;
import com.ocriscv.display.ScreenT4Buffer;
import com.ocriscv.display.ScreenT4StreamCodec;

import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import cpw.mods.fml.relauncher.Side;
import io.netty.buffer.ByteBuf;

/**
 * Server-to-client packet (ID {@value SmartTerminalPackets#PACKET_ID_FRAME}) delivering either an
 * MTU-bounded (&lt;= 24 KiB) Stream V3 / H.264 Stream V4 frame chunk reusing
 * {@link ScreenT4StreamCodec}, or a zero-payload local-direct state heartbeat when singleplayer
 * zero-copy {@code ScreenT4DirectSwapchain} is active.
 *
 * <p>
 * Strictly dedicated-server safe. Validates all header &amp; payload bounds BEFORE allocation.
 */
public class PacketSmartTerminalFrame implements IMessage {

    public static final byte HOST_FLAG_LOCAL_DIRECT = 1 << 0;
    public static final byte HOST_FLAG_VM_ACTIVE = 1 << 1;
    public static final byte HOST_FLAG_PIXEL_MODE = 1 << 2;
    public static final byte HOST_FLAG_HEARTBEAT_ONLY = 1 << 3;
    public static final int HOST_MODE_SHIFT = 4;
    public static final int HOST_MODE_MASK = 0x03;

    /** Fixed header bytes: 4(sid)+4(epoch)+4(seq)+4*2(w,h,idx,cnt)+1(flags)+1(hostFlags)+4(len) = 26. */
    public static final int HEADER_BYTES = 26;

    private int sessionId;
    private int streamEpoch;
    private int frameSeq;
    private int width;
    private int height;
    private int chunkIdx;
    private int chunkCount;
    private byte flags;
    private byte hostStateFlags;
    private byte[] payload = new byte[0];
    private boolean valid;

    public PacketSmartTerminalFrame() {}

    public PacketSmartTerminalFrame(int sessionId, int streamEpoch, int frameSeq, int width, int height, int chunkIdx,
        int chunkCount, byte flags, byte hostStateFlags, byte[] payload) {
        this.sessionId = sessionId;
        this.streamEpoch = streamEpoch;
        this.frameSeq = frameSeq;
        this.width = width;
        this.height = height;
        this.chunkIdx = chunkIdx;
        this.chunkCount = chunkCount;
        this.flags = flags;
        this.hostStateFlags = hostStateFlags;
        this.payload = (payload != null) ? payload : new byte[0];
        this.valid = validate(sessionId, width, height, chunkIdx, chunkCount, hostStateFlags, this.payload.length);
    }

    public static byte packHostStateFlags(boolean localDirectActive, boolean vmActive, boolean pixelModeActive,
        boolean heartbeatOnly, int displayMode) {
        int bits = 0;
        if (localDirectActive) {
            bits |= HOST_FLAG_LOCAL_DIRECT;
        }
        if (vmActive) {
            bits |= HOST_FLAG_VM_ACTIVE;
        }
        if (pixelModeActive) {
            bits |= HOST_FLAG_PIXEL_MODE;
        }
        if (heartbeatOnly) {
            bits |= HOST_FLAG_HEARTBEAT_ONLY;
        }
        bits |= ((displayMode & HOST_MODE_MASK) << HOST_MODE_SHIFT);
        return (byte) (bits & 0xFF);
    }

    public static PacketSmartTerminalFrame heartbeat(int sessionId, int width, int height, boolean localDirectActive,
        boolean vmActive, boolean pixelModeActive, int displayMode) {
        byte hostFlags = packHostStateFlags(localDirectActive, vmActive, pixelModeActive, true, displayMode);
        return new PacketSmartTerminalFrame(sessionId, 0, 0, width, height, 0, 1, (byte) 0, hostFlags, new byte[0]);
    }

    private static boolean validate(int sessionId, int width, int height, int chunkIdx, int chunkCount,
        byte hostStateFlags, int payloadLen) {
        if (sessionId <= 0 || !ScreenT4Buffer.isValidResolution(width, height)) {
            return false;
        }
        if ((hostStateFlags & HOST_FLAG_HEARTBEAT_ONLY) != 0) {
            return payloadLen == 0;
        }
        return chunkCount >= 1 && chunkCount <= ScreenT4StreamCodec.MAX_CHUNKS_PER_FRAME
            && chunkIdx >= 0
            && chunkIdx < chunkCount
            && payloadLen > 0
            && payloadLen <= ScreenT4StreamCodec.MAX_CHUNK_PAYLOAD_BYTES;
    }

    public int getSessionId() {
        return sessionId;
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

    public byte getHostStateFlags() {
        return hostStateFlags;
    }

    public boolean isLocalDirectActive() {
        return (hostStateFlags & HOST_FLAG_LOCAL_DIRECT) != 0;
    }

    public boolean isVmActive() {
        return (hostStateFlags & HOST_FLAG_VM_ACTIVE) != 0;
    }

    public boolean isPixelModeActive() {
        return (hostStateFlags & HOST_FLAG_PIXEL_MODE) != 0;
    }

    public boolean isHeartbeatOnly() {
        return (hostStateFlags & HOST_FLAG_HEARTBEAT_ONLY) != 0;
    }

    public int getDisplayMode() {
        return (hostStateFlags >>> HOST_MODE_SHIFT) & HOST_MODE_MASK;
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
        this.sessionId = buf.readInt();
        this.streamEpoch = buf.readInt();
        this.frameSeq = buf.readInt();
        this.width = buf.readShort() & 0xFFFF;
        this.height = buf.readShort() & 0xFFFF;
        this.chunkIdx = buf.readShort() & 0xFFFF;
        this.chunkCount = buf.readShort() & 0xFFFF;
        this.flags = buf.readByte();
        this.hostStateFlags = buf.readByte();
        int payloadLen = buf.readInt();

        if (payloadLen < 0 || payloadLen > ScreenT4StreamCodec.MAX_CHUNK_PAYLOAD_BYTES
            || payloadLen > buf.readableBytes()) {
            return;
        }
        if (!validate(
            this.sessionId,
            this.width,
            this.height,
            this.chunkIdx,
            this.chunkCount,
            this.hostStateFlags,
            payloadLen)) {
            return;
        }
        if (payloadLen > 0) {
            byte[] data = new byte[payloadLen];
            buf.readBytes(data);
            this.payload = data;
        }
        this.valid = true;
    }

    @Override
    public void toBytes(ByteBuf buf) {
        buf.writeInt(this.sessionId);
        buf.writeInt(this.streamEpoch);
        buf.writeInt(this.frameSeq);
        buf.writeShort(this.width & 0xFFFF);
        buf.writeShort(this.height & 0xFFFF);
        buf.writeShort(this.chunkIdx & 0xFFFF);
        buf.writeShort(this.chunkCount & 0xFFFF);
        buf.writeByte(this.flags);
        buf.writeByte(this.hostStateFlags);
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

    public static final class Handler implements IMessageHandler<PacketSmartTerminalFrame, IMessage> {

        @Override
        public IMessage onMessage(PacketSmartTerminalFrame message, MessageContext ctx) {
            if (ctx != null && ctx.side == Side.CLIENT && message != null && message.valid && OcRiscVMod.proxy != null) {
                OcRiscVMod.proxy.handleSmartTerminalFrame(message);
            }
            return null;
        }
    }
}
