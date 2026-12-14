package com.ocriscv.terminal;

import net.minecraft.entity.player.EntityPlayerMP;

import com.ocriscv.display.PacketScreenT4StreamAck;

import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import io.netty.buffer.ByteBuf;

/**
 * Client-to-server Stream V3 / H.264 Stream V4 ACK / NACK flow-control packet (ID
 * {@value SmartTerminalPackets#PACKET_ID_ACK}) keeping multiplayer wireless Smart Terminal
 * streaming tear-free and responsive.
 *
 * <p>
 * Strictly dedicated-server safe.
 */
public class PacketSmartTerminalAck implements IMessage {

    public static final int WIRE_BYTES = 17;

    private int sessionId;
    private int streamEpoch;
    private int lastAppliedSeq;
    private byte flags;
    private int recvWindowBytes;
    private boolean valid;

    public PacketSmartTerminalAck() {}

    public PacketSmartTerminalAck(int sessionId, int streamEpoch, int lastAppliedSeq, byte flags, int recvWindowBytes) {
        this.sessionId = sessionId;
        this.streamEpoch = streamEpoch;
        this.lastAppliedSeq = lastAppliedSeq;
        this.flags = flags;
        this.recvWindowBytes = clampWindow(recvWindowBytes);
        this.valid = sessionId > 0;
    }

    private static int clampWindow(int window) {
        if (window <= 0) {
            return 0;
        }
        return Math.min(window, PacketScreenT4StreamAck.MAX_RECV_WINDOW_BYTES);
    }

    public int getSessionId() {
        return sessionId;
    }

    public int getStreamEpoch() {
        return streamEpoch;
    }

    public int getLastAppliedSeq() {
        return lastAppliedSeq;
    }

    public byte getFlags() {
        return flags;
    }

    public boolean supportsH264() {
        return (flags & PacketScreenT4StreamAck.FLAG_CODEC_H264) != 0;
    }

    public int getRecvWindowBytes() {
        return recvWindowBytes;
    }

    public boolean isValid() {
        return valid;
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        this.valid = false;
        if (buf == null || buf.readableBytes() < WIRE_BYTES) {
            return;
        }
        this.sessionId = buf.readInt();
        this.streamEpoch = buf.readInt();
        this.lastAppliedSeq = buf.readInt();
        this.flags = buf.readByte();
        this.recvWindowBytes = clampWindow(buf.readInt());
        this.valid = this.sessionId > 0;
    }

    @Override
    public void toBytes(ByteBuf buf) {
        buf.writeInt(this.sessionId);
        buf.writeInt(this.streamEpoch);
        buf.writeInt(this.lastAppliedSeq);
        buf.writeByte(this.flags);
        buf.writeInt(clampWindow(this.recvWindowBytes));
    }

    public static final class Handler implements IMessageHandler<PacketSmartTerminalAck, IMessage> {

        @Override
        public IMessage onMessage(PacketSmartTerminalAck message, MessageContext ctx) {
            if (message == null || !message.valid || ctx == null || ctx.getServerHandler() == null) {
                return null;
            }
            final EntityPlayerMP player = ctx.getServerHandler().playerEntity;
            if (player == null) {
                return null;
            }
            final int sid = message.sessionId;
            final int epoch = message.streamEpoch;
            final int seq = message.lastAppliedSeq;
            final byte ackFlags = message.flags;
            final int window = message.recvWindowBytes;
            SmartTerminalPackets.enqueueServerTask(new Runnable() {

                @Override
                public void run() {
                    SmartTerminalManager.handleAck(player, sid, epoch, seq, ackFlags, window);
                }
            });
            return null;
        }
    }
}
