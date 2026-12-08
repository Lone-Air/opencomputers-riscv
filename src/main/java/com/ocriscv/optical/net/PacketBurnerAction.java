package com.ocriscv.optical.net;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.tileentity.TileEntity;

import com.ocriscv.optical.TileEntityOpticalBurner;

import cpw.mods.fml.common.network.ByteBufUtils;
import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import io.netty.buffer.ByteBuf;

/**
 * Client-to-server packet triggering an action on an {@link TileEntityOpticalBurner} from its GUI.
 */
public class PacketBurnerAction implements IMessage {

    public static final int ACTION_REFRESH_ISOS = 0;
    public static final int ACTION_BURN_ISO = 1;
    public static final int ACTION_ERASE = 2;
    public static final int ACTION_FINALIZE = 3;
    public static final int ACTION_EJECT = 4;

    private static final int MAX_ISO_NAME_LEN = 256;

    private int action;
    private int x;
    private int y;
    private int z;
    private String isoName;

    public PacketBurnerAction() {
        this.isoName = "";
    }

    public PacketBurnerAction(int action, int x, int y, int z, String isoName) {
        this.action = action;
        this.x = x;
        this.y = y;
        this.z = z;
        this.isoName = isoName != null ? isoName : "";
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        this.action = buf.readByte();
        this.x = buf.readInt();
        this.y = buf.readInt();
        this.z = buf.readInt();
        String raw = ByteBufUtils.readUTF8String(buf);
        if (raw == null) {
            this.isoName = "";
        } else if (raw.length() > MAX_ISO_NAME_LEN) {
            this.isoName = raw.substring(0, MAX_ISO_NAME_LEN);
        } else {
            this.isoName = raw;
        }
    }

    @Override
    public void toBytes(ByteBuf buf) {
        buf.writeByte(this.action);
        buf.writeInt(this.x);
        buf.writeInt(this.y);
        buf.writeInt(this.z);
        String safe = this.isoName != null ? this.isoName : "";
        if (safe.length() > MAX_ISO_NAME_LEN) {
            safe = safe.substring(0, MAX_ISO_NAME_LEN);
        }
        ByteBufUtils.writeUTF8String(buf, safe);
    }

    public static final class Handler implements IMessageHandler<PacketBurnerAction, IMessage> {

        @Override
        public IMessage onMessage(PacketBurnerAction message, MessageContext ctx) {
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
            if (!(te instanceof TileEntityOpticalBurner)) {
                return null;
            }
            TileEntityOpticalBurner burner = (TileEntityOpticalBurner) te;
            String status;
            switch (message.action) {
                case ACTION_REFRESH_ISOS:
                    status = burner.isBurning() ? burner.getLastStatus() : "Refreshed ISO list";
                    break;
                case ACTION_BURN_ISO:
                    status = burner.startServerIsoBurn(message.isoName);
                    break;
                case ACTION_ERASE:
                    status = burner.eraseFromGui();
                    break;
                case ACTION_FINALIZE:
                    status = burner.finalizeFromGui();
                    break;
                case ACTION_EJECT:
                    status = burner.ejectFromGui();
                    break;
                default:
                    status = burner.getLastStatus();
                    break;
            }
            OcRiscVNetwork.INSTANCE
                .sendTo(PacketIsoListSync.fromServer(message.x, message.y, message.z, status), player);
            return null;
        }
    }
}
