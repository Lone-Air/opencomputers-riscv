package com.ocriscv.display;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.tileentity.TileEntity;

import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import io.netty.buffer.ByteBuf;

/**
 * Client-to-server Stream V3 acknowledgement, capability opt-in, GUI priority notification, and
 * keyframe recovery request for a {@link TileEntityScreenT4}.
 *
 * <p>
 * Dedicated-server safe: marshals onto the Minecraft server tick thread via
 * {@link ScreenT4Packets#enqueueServerTask(Runnable)} and validates {@code VIEW_RANGE_SQ} (64^2)
 * and live multiblock origin before mutating stream state.
 */
public class PacketScreenT4StreamAck implements IMessage {

    public static final byte FLAG_GUI_OPEN = 0x01;
    public static final byte FLAG_WANT_KEYFRAME = 0x02;
    public static final byte FLAG_STREAM_V3 = 0x04;
    public static final byte FLAG_CODEC_H264 = 0x10;

    /** Fixed wire size: 3*4 (xyz) + 4 (epoch) + 4 (lastAppliedSeq) + 1 (flags) + 4 (recvWindow). */
    public static final int WIRE_BYTES = 25;

    /** Upper clamp for client-reported receive window hint (1 MiB). */
    public static final int MAX_RECV_WINDOW_BYTES = 1024 * 1024;

    private int x;
    private int y;
    private int z;
    private int streamEpoch;
    private int lastAppliedSeq;
    private byte flags;
    private int recvWindowBytes;
    private boolean valid;

    public PacketScreenT4StreamAck() {
        this.valid = false;
    }

    public PacketScreenT4StreamAck(int x, int y, int z, int streamEpoch, int lastAppliedSeq, byte flags,
        int recvWindowBytes) {
        this.x = x;
        this.y = y;
        this.z = z;
        this.streamEpoch = streamEpoch;
        this.lastAppliedSeq = lastAppliedSeq;
        this.flags = flags;
        this.recvWindowBytes = clampWindow(recvWindowBytes);
        this.valid = true;
    }

    private static int clampWindow(int window) {
        if (window <= 0) {
            return 0;
        }
        return Math.min(window, MAX_RECV_WINDOW_BYTES);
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

    public int getLastAppliedSeq() {
        return lastAppliedSeq;
    }

    public byte getFlags() {
        return flags;
    }

    public boolean supportsH264() {
        return (flags & FLAG_CODEC_H264) != 0;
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
        this.x = buf.readInt();
        this.y = buf.readInt();
        this.z = buf.readInt();
        this.streamEpoch = buf.readInt();
        this.lastAppliedSeq = buf.readInt();
        this.flags = buf.readByte();
        this.recvWindowBytes = clampWindow(buf.readInt());
        this.valid = true;
    }

    @Override
    public void toBytes(ByteBuf buf) {
        buf.writeInt(this.x);
        buf.writeInt(this.y);
        buf.writeInt(this.z);
        buf.writeInt(this.streamEpoch);
        buf.writeInt(this.lastAppliedSeq);
        buf.writeByte(this.flags);
        buf.writeInt(clampWindow(this.recvWindowBytes));
    }

    public static final class Handler implements IMessageHandler<PacketScreenT4StreamAck, IMessage> {

        @Override
        public IMessage onMessage(PacketScreenT4StreamAck message, MessageContext ctx) {
            if (message == null || !message.valid || ctx == null || ctx.getServerHandler() == null) {
                return null;
            }
            final EntityPlayerMP player = ctx.getServerHandler().playerEntity;
            if (player == null) {
                return null;
            }
            final int tx = message.x;
            final int ty = message.y;
            final int tz = message.z;
            final int epoch = message.streamEpoch;
            final int seq = message.lastAppliedSeq;
            final byte ackFlags = message.flags;
            final int window = message.recvWindowBytes;
            ScreenT4Packets.enqueueServerTask(new Runnable() {

                @Override
                public void run() {
                    handleOnServerThread(player, tx, ty, tz, epoch, seq, ackFlags, window);
                }
            });
            return null;
        }

        static void handleOnServerThread(EntityPlayerMP player, int x, int y, int z, int streamEpoch,
            int lastAppliedSeq, byte flags, int recvWindowBytes) {
            if (player == null || player.worldObj == null || player.worldObj.isRemote || player.isDead) {
                return;
            }
            if (!player.worldObj.blockExists(x, y, z)) {
                return;
            }
            TileEntity te = player.worldObj.getTileEntity(x, y, z);
            if (!(te instanceof TileEntityScreenT4)) {
                return;
            }
            TileEntityScreenT4 origin = ((TileEntityScreenT4) te).getOrigin();
            if (origin == null || origin.isUnloadedOrInvalid()) {
                return;
            }
            if (origin.getDistanceSqToMultiBlock(player.posX, player.posY, player.posZ)
                > TileEntityScreenT4.VIEW_RANGE_SQ) {
                return;
            }
            origin.handleClientStreamAck(player, streamEpoch, lastAppliedSeq, flags, recvWindowBytes);
        }
    }
}
