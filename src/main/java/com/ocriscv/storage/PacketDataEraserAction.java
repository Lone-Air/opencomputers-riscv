package com.ocriscv.storage;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.tileentity.TileEntity;

import com.ocriscv.display.ScreenT4Packets;
import com.ocriscv.optical.net.OcRiscVNetwork;

import cpw.mods.fml.common.network.ByteBufUtils;
import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import io.netty.buffer.ByteBuf;

/**
 * Client-to-server packet (discriminator ID {@value #PACKET_ID}) dispatching Refresh or Confirmed
 * Erase actions to a {@link TileEntityDataEraser}.
 *
 * <p>
 * Strictly enforces anti-DoS string bounds, block existence, player reach ({@code <= 64.0D}),
 * open {@link ContainerDataEraser} ownership, and explicit two-step {@code confirmed} flag before
 * performing any erasure. Strictly dedicated-server safe (zero client/LWJGL imports).
 */
public class PacketDataEraserAction implements IMessage {

    public static final int PACKET_ID = 13;

    public static final int ACTION_REFRESH = 0;
    public static final int ACTION_ERASE = 1;

    public static final int MAX_TARGET_ID_LEN = 64;

    private static final int FLAG_CONFIRMED = 1;

    private int action;
    private int x;
    private int y;
    private int z;
    private String targetId;
    private boolean confirmed;

    public PacketDataEraserAction() {
        this.targetId = "";
    }

    public PacketDataEraserAction(int action, int x, int y, int z, String targetId, boolean confirmed) {
        this.action = action;
        this.x = x;
        this.y = y;
        this.z = z;
        this.targetId = clampString(targetId, MAX_TARGET_ID_LEN);
        this.confirmed = confirmed;
    }

    public int getAction() {
        return action;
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

    public String getTargetId() {
        return targetId;
    }

    public boolean isConfirmed() {
        return confirmed;
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        if (buf.readableBytes() < 13) {
            this.action = ACTION_REFRESH;
            this.x = 0;
            this.y = 0;
            this.z = 0;
            this.targetId = "";
            this.confirmed = false;
            buf.readerIndex(buf.writerIndex());
            return;
        }
        this.action = buf.readByte();
        this.x = buf.readInt();
        this.y = buf.readInt();
        this.z = buf.readInt();
        this.targetId = clampString(readBoundedUtf8(buf, MAX_TARGET_ID_LEN), MAX_TARGET_ID_LEN);
        this.confirmed = buf.isReadable() && ((buf.readByte() & FLAG_CONFIRMED) != 0);
    }

    @Override
    public void toBytes(ByteBuf buf) {
        buf.writeByte(this.action);
        buf.writeInt(this.x);
        buf.writeInt(this.y);
        buf.writeInt(this.z);
        ByteBufUtils.writeUTF8String(buf, clampString(this.targetId, MAX_TARGET_ID_LEN));
        buf.writeByte(this.confirmed ? FLAG_CONFIRMED : 0);
    }

    static String readBoundedUtf8(ByteBuf buf, int maxChars) {
        if (!buf.isReadable()) {
            return "";
        }
        int readerIdx = buf.readerIndex();
        int utfLen;
        try {
            utfLen = ByteBufUtils.readVarInt(buf, 2);
        } catch (IndexOutOfBoundsException | IllegalArgumentException e) {
            buf.readerIndex(buf.writerIndex());
            return "";
        }
        int maxBytes = maxChars * 4;
        if (utfLen < 0 || utfLen > maxBytes || utfLen > buf.readableBytes()) {
            // Discard entire remaining malformed tail so subsequent reads never consume trailing garbage
            buf.readerIndex(buf.writerIndex());
            return "";
        }
        buf.readerIndex(readerIdx);
        return ByteBufUtils.readUTF8String(buf);
    }

    private static String clampString(String s, int maxLen) {
        if (s == null) {
            return "";
        }
        return s.length() > maxLen ? s.substring(0, maxLen) : s;
    }

    public static final class Handler implements IMessageHandler<PacketDataEraserAction, IMessage> {

        @Override
        public IMessage onMessage(final PacketDataEraserAction message, MessageContext ctx) {
            final EntityPlayerMP player = ctx.getServerHandler().playerEntity;
            if (player == null) {
                return null;
            }
            ScreenT4Packets.enqueueServerTask(new Runnable() {

                @Override
                public void run() {
                    if (player.isDead || player.worldObj == null) {
                        return;
                    }
                    if (!(player.openContainer instanceof ContainerDataEraser)) {
                        return;
                    }
                    if (!player.worldObj.blockExists(message.x, message.y, message.z)) {
                        return;
                    }
                    if (player.getDistanceSq(message.x + 0.5D, message.y + 0.5D, message.z + 0.5D) > 64.0D) {
                        return;
                    }
                    TileEntity te = player.worldObj.getTileEntity(message.x, message.y, message.z);
                    if (!(te instanceof TileEntityDataEraser)) {
                        return;
                    }
                    TileEntityDataEraser eraser = (TileEntityDataEraser) te;
                    if (((ContainerDataEraser) player.openContainer).getEraser() != eraser) {
                        return;
                    }

                    if (message.action == ACTION_REFRESH) {
                        eraser.recordRefreshedStatus();
                    } else if (message.action == ACTION_ERASE) {
                        eraser.eraseTargetFromGui(message.targetId, message.confirmed);
                    }
                    OcRiscVNetwork.INSTANCE.sendTo(PacketDataEraserState.fromServer(eraser), player);
                }
            });
            return null;
        }
    }
}
