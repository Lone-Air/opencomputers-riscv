package com.ocriscv.storage.net;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import com.ocriscv.OcRiscVMod;
import com.ocriscv.storage.ServerDiskRegistry;
import com.ocriscv.storage.TileEntityDataDownloader;
import com.ocriscv.storage.disk.DiskImageFormat;

import cpw.mods.fml.common.network.ByteBufUtils;
import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import cpw.mods.fml.relauncher.Side;
import io.netty.buffer.ByteBuf;

/**
 * Server-to-client packet (ID {@code 12}) syncing the server virtual disk image catalog and
 * current status of a {@link TileEntityDataDownloader}.
 *
 * <p>
 * Strictly dedicated-server safe: contains zero {@code Gui*}, {@code net.minecraft.client.*}, or
 * {@code org.lwjgl.*} references and dispatches solely through
 * {@link com.ocriscv.CommonProxy#handleDataDownloaderSync}.
 */
public class PacketDataDownloaderSync implements IMessage {

    public static final int MAX_ENTRIES = 256;
    public static final int MAX_STRING_LEN = 256;

    /**
     * Lightweight side-safe immutable descriptor for a server-hosted virtual disk image.
     */
    public static final class DiskImageInfo {

        public final String name;
        public final String formatBadge;
        public final long virtualSizeBytes;
        public final long fileSizeBytes;
        public final boolean exactSize;
        public final boolean valid;
        public final String errorReason;

        public DiskImageInfo(String name, String formatBadge, long virtualSizeBytes, long fileSizeBytes,
            boolean exactSize, boolean valid, String errorReason) {
            this.name = clampString(name);
            this.formatBadge = formatBadge != null && !formatBadge.isEmpty() ? clampString(formatBadge)
                : DiskImageFormat.UNKNOWN.getBadge();
            this.virtualSizeBytes = Math.max(0L, virtualSizeBytes);
            this.fileSizeBytes = Math.max(0L, fileSizeBytes);
            this.exactSize = exactSize;
            this.valid = valid;
            this.errorReason = clampString(errorReason);
        }
    }

    private int x;
    private int y;
    private int z;
    private String activeImage;
    private String status;
    private List<DiskImageInfo> images;

    public PacketDataDownloaderSync() {
        this.activeImage = "";
        this.status = "";
        this.images = Collections.emptyList();
    }

    public PacketDataDownloaderSync(int x, int y, int z, String activeImage, String status,
        List<DiskImageInfo> images) {
        this.x = x;
        this.y = y;
        this.z = z;
        this.activeImage = clampString(activeImage);
        this.status = clampString(status);
        this.images = images != null ? images : Collections.<DiskImageInfo>emptyList();
    }

    public static PacketDataDownloaderSync fromServer(TileEntityDataDownloader downloader, String statusOverride) {
        List<ServerDiskRegistry.DiskImageEntry> raw = ServerDiskRegistry.listImages();
        int count = Math.min(raw.size(), MAX_ENTRIES);
        List<DiskImageInfo> list = new ArrayList<DiskImageInfo>(count);
        for (int i = 0; i < count; i++) {
            ServerDiskRegistry.DiskImageEntry entry = raw.get(i);
            list.add(
                new DiskImageInfo(
                    entry.name,
                    entry.format.getBadge(),
                    entry.virtualSizeBytes,
                    entry.fileSizeBytes,
                    entry.exactSize,
                    entry.valid,
                    entry.errorReason));
        }
        String effectiveStatus = (statusOverride != null && !statusOverride.isEmpty()) ? statusOverride
            : downloader.getLastStatus();
        return new PacketDataDownloaderSync(
            downloader.xCoord,
            downloader.yCoord,
            downloader.zCoord,
            downloader.getActiveImageName(),
            effectiveStatus,
            list);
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

    public String getActiveImage() {
        return activeImage;
    }

    public String getStatus() {
        return status;
    }

    public List<DiskImageInfo> getImages() {
        return images;
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        this.x = buf.readInt();
        this.y = buf.readInt();
        this.z = buf.readInt();
        this.activeImage = clampString(PacketDataDownloaderAction.readBoundedUtf8(buf, MAX_STRING_LEN));
        this.status = clampString(PacketDataDownloaderAction.readBoundedUtf8(buf, MAX_STRING_LEN));

        if (buf.readableBytes() < 4) {
            this.images = Collections.emptyList();
            return;
        }
        int count = buf.readInt();
        if (count < 0) {
            count = 0;
        }
        if (count > MAX_ENTRIES) {
            count = MAX_ENTRIES;
        }
        List<DiskImageInfo> list = new ArrayList<DiskImageInfo>(count);
        for (int i = 0; i < count; i++) {
            if (!buf.isReadable()) {
                break;
            }
            String name = clampString(PacketDataDownloaderAction.readBoundedUtf8(buf, MAX_STRING_LEN));
            String badge = clampString(PacketDataDownloaderAction.readBoundedUtf8(buf, 16));
            if (buf.readableBytes() < 17) {
                break;
            }
            long vSize = buf.readLong();
            long fSize = buf.readLong();
            byte flags = buf.readByte();
            boolean exact = (flags & 1) != 0;
            boolean valid = (flags & 2) != 0;
            String err = valid ? "" : clampString(PacketDataDownloaderAction.readBoundedUtf8(buf, MAX_STRING_LEN));
            list.add(new DiskImageInfo(name, badge, vSize, fSize, exact, valid, err));
        }
        this.images = list;
    }

    @Override
    public void toBytes(ByteBuf buf) {
        buf.writeInt(this.x);
        buf.writeInt(this.y);
        buf.writeInt(this.z);
        ByteBufUtils.writeUTF8String(buf, clampString(this.activeImage));
        ByteBufUtils.writeUTF8String(buf, clampString(this.status));

        int count = Math.min(this.images.size(), MAX_ENTRIES);
        buf.writeInt(count);
        for (int i = 0; i < count; i++) {
            DiskImageInfo info = this.images.get(i);
            ByteBufUtils.writeUTF8String(buf, clampString(info.name));
            ByteBufUtils.writeUTF8String(buf, clampBadge(info.formatBadge));
            buf.writeLong(info.virtualSizeBytes);
            buf.writeLong(info.fileSizeBytes);
            int flags = (info.exactSize ? 1 : 0) | (info.valid ? 2 : 0);
            buf.writeByte(flags);
            if (!info.valid) {
                ByteBufUtils.writeUTF8String(buf, clampString(info.errorReason));
            }
        }
    }

    private static String clampBadge(String s) {
        if (s == null || s.isEmpty()) {
            return DiskImageFormat.UNKNOWN.getBadge();
        }
        return s.length() > 16 ? s.substring(0, 16) : s;
    }

    private static String clampString(String s) {
        if (s == null) {
            return "";
        }
        return s.length() > MAX_STRING_LEN ? s.substring(0, MAX_STRING_LEN) : s;
    }

    public static final class Handler implements IMessageHandler<PacketDataDownloaderSync, IMessage> {

        @Override
        public IMessage onMessage(PacketDataDownloaderSync message, MessageContext ctx) {
            if (ctx.side == Side.CLIENT && OcRiscVMod.proxy != null) {
                OcRiscVMod.proxy.handleDataDownloaderSync(
                    message.x,
                    message.y,
                    message.z,
                    message.activeImage,
                    message.status,
                    message.images);
            }
            return null;
        }
    }
}
