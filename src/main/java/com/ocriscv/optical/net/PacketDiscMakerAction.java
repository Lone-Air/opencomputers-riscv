package com.ocriscv.optical.net;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.tileentity.TileEntity;

import com.ocriscv.optical.TileEntityOpticalDiscMaker;

import cpw.mods.fml.common.network.ByteBufUtils;
import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import io.netty.buffer.ByteBuf;

/**
 * Client-to-server packet (ID {@code 6}) triggering configuration or fabrication actions on a
 * {@link TileEntityOpticalDiscMaker} from its GUI. Validates block existence and player reach
 * ({@code <= 64.0D}) on the server before acting and replies with {@link PacketDiscMakerSync}.
 */
public class PacketDiscMakerAction implements IMessage {

    public static final int ACTION_REFRESH = 0;
    public static final int ACTION_START = 1;
    public static final int ACTION_CANCEL = 2;
    public static final int ACTION_SET_CONFIG = 3;

    private static final int MAX_IMAGE_ID_LEN = 256;

    private int action;
    private int x;
    private int y;
    private int z;
    private int formatId;
    private int modeId;
    private String imageId;

    public PacketDiscMakerAction() {
        this.imageId = "";
    }

    public PacketDiscMakerAction(int action, int x, int y, int z, int formatId, int modeId, String imageId) {
        this.action = action;
        this.x = x;
        this.y = y;
        this.z = z;
        this.formatId = formatId;
        this.modeId = modeId;
        this.imageId = imageId != null ? imageId : "";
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

    public int getFormatId() {
        return formatId;
    }

    public int getModeId() {
        return modeId;
    }

    public String getImageId() {
        return imageId;
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        this.action = buf.readByte();
        this.x = buf.readInt();
        this.y = buf.readInt();
        this.z = buf.readInt();
        this.formatId = buf.readByte();
        this.modeId = buf.readByte();
        String raw = ByteBufUtils.readUTF8String(buf);
        if (raw == null) {
            this.imageId = "";
        } else if (raw.length() > MAX_IMAGE_ID_LEN) {
            this.imageId = raw.substring(0, MAX_IMAGE_ID_LEN);
        } else {
            this.imageId = raw;
        }
    }

    @Override
    public void toBytes(ByteBuf buf) {
        buf.writeByte(this.action);
        buf.writeInt(this.x);
        buf.writeInt(this.y);
        buf.writeInt(this.z);
        buf.writeByte(this.formatId);
        buf.writeByte(this.modeId);
        String safe = this.imageId != null ? this.imageId : "";
        if (safe.length() > MAX_IMAGE_ID_LEN) {
            safe = safe.substring(0, MAX_IMAGE_ID_LEN);
        }
        ByteBufUtils.writeUTF8String(buf, safe);
    }

    public static final class Handler implements IMessageHandler<PacketDiscMakerAction, IMessage> {

        @Override
        public IMessage onMessage(PacketDiscMakerAction message, MessageContext ctx) {
            EntityPlayerMP player = ctx.getServerHandler().playerEntity;
            if (player == null || player.worldObj == null) {
                return null;
            }
            if (!player.worldObj.blockExists(message.x, message.y, message.z)) {
                return null;
            }
            if (player.getDistanceSq(message.x + 0.5D, message.y + 0.5D, message.z + 0.5D) > 64.0D) {
                return null;
            }
            TileEntity te = player.worldObj.getTileEntity(message.x, message.y, message.z);
            if (!(te instanceof TileEntityOpticalDiscMaker)) {
                return null;
            }
            TileEntityOpticalDiscMaker maker = (TileEntityOpticalDiscMaker) te;
            String status;
            switch (message.action) {
                case ACTION_REFRESH:
                    status = maker.isBusy() ? maker.getLastStatus() : "Refreshed image list";
                    break;
                case ACTION_START:
                    status = maker.startFabricationFromGui(message.formatId, message.modeId, message.imageId);
                    break;
                case ACTION_CANCEL:
                    status = maker.cancelFromGui();
                    break;
                case ACTION_SET_CONFIG:
                    status = maker.setConfigFromGui(message.formatId, message.modeId, message.imageId);
                    break;
                default:
                    status = maker.getLastStatus();
                    break;
            }
            OcRiscVNetwork.INSTANCE.sendTo(PacketDiscMakerSync.fromServer(maker, status), player);
            return null;
        }
    }
}
