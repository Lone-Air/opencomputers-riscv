package com.ocriscv.storage.net;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.tileentity.TileEntity;

import com.ocriscv.optical.net.OcRiscVNetwork;
import com.ocriscv.storage.TileEntityDataDownloader;
import com.ocriscv.storage.gui.ContainerDataDownloader;

import cpw.mods.fml.common.network.ByteBufUtils;
import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import io.netty.buffer.ByteBuf;

/**
 * Client-to-server packet (ID {@code 11}) dispatching Refresh, Start Download, or Cancel actions
 * to a {@link TileEntityDataDownloader}. Strictly enforces anti-DoS string bounds, block existence,
 * player reach ({@code <= 64.0D}), and open {@link ContainerDataDownloader} ownership before acting.
 */
public class PacketDataDownloaderAction implements IMessage {

    public static final int ACTION_REFRESH = 0;
    public static final int ACTION_START = 1;
    public static final int ACTION_CANCEL = 2;

    public static final int MAX_IMAGE_NAME_LEN = 256;

    private int action;
    private int x;
    private int y;
    private int z;
    private String imageName;

    public PacketDataDownloaderAction() {
        this.imageName = "";
    }

    public PacketDataDownloaderAction(int action, int x, int y, int z, String imageName) {
        this.action = action;
        this.x = x;
        this.y = y;
        this.z = z;
        this.imageName = clampString(imageName);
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

    public String getImageName() {
        return imageName;
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        this.action = buf.readByte();
        this.x = buf.readInt();
        this.y = buf.readInt();
        this.z = buf.readInt();
        this.imageName = clampString(readBoundedUtf8(buf, MAX_IMAGE_NAME_LEN));
    }

    @Override
    public void toBytes(ByteBuf buf) {
        buf.writeByte(this.action);
        buf.writeInt(this.x);
        buf.writeInt(this.y);
        buf.writeInt(this.z);
        ByteBufUtils.writeUTF8String(buf, clampString(this.imageName));
    }

    static String readBoundedUtf8(ByteBuf buf, int maxChars) {
        if (!buf.isReadable()) {
            return "";
        }
        int readerIdx = buf.readerIndex();
        int utfLen = ByteBufUtils.readVarInt(buf, 2);
        int maxBytes = maxChars * 4;
        if (utfLen < 0 || utfLen > maxBytes || utfLen > buf.readableBytes()) {
            // Rewind safely and skip malformed tail to prevent OOM allocation
            buf.readerIndex(Math.min(buf.writerIndex(), readerIdx + buf.readableBytes()));
            return "";
        }
        buf.readerIndex(readerIdx);
        return ByteBufUtils.readUTF8String(buf);
    }

    private static String clampString(String s) {
        if (s == null) {
            return "";
        }
        return s.length() > MAX_IMAGE_NAME_LEN ? s.substring(0, MAX_IMAGE_NAME_LEN) : s;
    }

    public static final class Handler implements IMessageHandler<PacketDataDownloaderAction, IMessage> {

        @Override
        public IMessage onMessage(PacketDataDownloaderAction message, MessageContext ctx) {
            EntityPlayerMP player = ctx.getServerHandler().playerEntity;
            if (player == null || player.worldObj == null) {
                return null;
            }
            if (!(player.openContainer instanceof ContainerDataDownloader)) {
                return null;
            }
            if (!player.worldObj.blockExists(message.x, message.y, message.z)) {
                return null;
            }
            if (player.getDistanceSq(message.x + 0.5D, message.y + 0.5D, message.z + 0.5D) > 64.0D) {
                return null;
            }
            TileEntity te = player.worldObj.getTileEntity(message.x, message.y, message.z);
            if (!(te instanceof TileEntityDataDownloader)) {
                return null;
            }
            TileEntityDataDownloader downloader = (TileEntityDataDownloader) te;
            if (((ContainerDataDownloader) player.openContainer).getDownloader() != downloader) {
                return null;
            }

            String status;
            switch (message.action) {
                case ACTION_REFRESH:
                    status = downloader.isBusy() ? downloader.getLastStatus() : "Refreshed disk image list";
                    break;
                case ACTION_START:
                    status = downloader.startDownloadFromGui(message.imageName);
                    break;
                case ACTION_CANCEL:
                    status = downloader.cancelDownload();
                    break;
                default:
                    status = downloader.getLastStatus();
                    break;
            }
            OcRiscVNetwork.INSTANCE.sendTo(PacketDataDownloaderSync.fromServer(downloader, status), player);
            return null;
        }
    }
}
