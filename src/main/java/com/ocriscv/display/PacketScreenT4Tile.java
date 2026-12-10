package com.ocriscv.display;

import com.ocriscv.OcRiscVMod;

import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import cpw.mods.fml.relauncher.Side;
import io.netty.buffer.ByteBuf;

/**
 * Server-to-client packet delivering Deflate-compressed {@code 32x32} dirty-tile TrueColor pixel
 * deltas to a {@link TileEntityScreenT4} on the client.
 *
 * <p>
 * Payload length is strictly capped at {@link ScreenT4Buffer#MAX_PACKET_PAYLOAD_BYTES} (24 KiB).
 */
public class PacketScreenT4Tile implements IMessage {

    private int x;
    private int y;
    private int z;
    private int width;
    private int height;
    private int seq;
    private byte[] payload;

    public PacketScreenT4Tile() {
        this.payload = new byte[0];
    }

    public PacketScreenT4Tile(int x, int y, int z, int width, int height, int seq, byte[] payload) {
        this.x = x;
        this.y = y;
        this.z = z;
        this.width = width;
        this.height = height;
        this.seq = seq;
        this.payload = payload != null ? payload : new byte[0];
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

    public int getWidth() {
        return width;
    }

    public int getHeight() {
        return height;
    }

    public int getSeq() {
        return seq;
    }

    public byte[] getPayload() {
        return payload;
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        this.x = buf.readInt();
        this.y = buf.readInt();
        this.z = buf.readInt();
        this.width = buf.readShort() & 0xFFFF;
        this.height = buf.readShort() & 0xFFFF;
        this.seq = buf.readInt();
        int len = buf.readInt();
        if (len <= 0 || len > ScreenT4Buffer.MAX_PACKET_PAYLOAD_BYTES || len > buf.readableBytes()) {
            this.payload = new byte[0];
            return;
        }
        byte[] data = new byte[len];
        buf.readBytes(data);
        this.payload = data;
    }

    @Override
    public void toBytes(ByteBuf buf) {
        buf.writeInt(this.x);
        buf.writeInt(this.y);
        buf.writeInt(this.z);
        buf.writeShort(this.width & 0xFFFF);
        buf.writeShort(this.height & 0xFFFF);
        buf.writeInt(this.seq);
        byte[] safe = this.payload != null ? this.payload : new byte[0];
        if (safe.length > ScreenT4Buffer.MAX_PACKET_PAYLOAD_BYTES) {
            buf.writeInt(0);
            return;
        }
        buf.writeInt(safe.length);
        if (safe.length > 0) {
            buf.writeBytes(safe);
        }
    }

    public static final class Handler implements IMessageHandler<PacketScreenT4Tile, IMessage> {

        @Override
        public IMessage onMessage(PacketScreenT4Tile message, MessageContext ctx) {
            if (ctx.side == Side.CLIENT && message.payload != null
                && message.payload.length > 0
                && OcRiscVMod.proxy != null) {
                OcRiscVMod.proxy.handleScreenT4TilePacket(
                    message.x,
                    message.y,
                    message.z,
                    message.width,
                    message.height,
                    message.seq,
                    message.payload);
            }
            return null;
        }
    }
}
