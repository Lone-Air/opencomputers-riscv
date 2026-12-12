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
    public static final int MAX_RAIDS = 64;
    public static final int MAX_STRING_LEN = 256;
    public static final int MAX_TARGET_ID_LEN = 64;
    public static final int MAX_RAID_LABEL_LEN = 32;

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
            this.name = clampString(name, MAX_STRING_LEN);
            this.formatBadge = formatBadge != null && !formatBadge.isEmpty() ? clampString(formatBadge, 16)
                : DiskImageFormat.UNKNOWN.getBadge();
            this.virtualSizeBytes = Math.max(0L, virtualSizeBytes);
            this.fileSizeBytes = Math.max(0L, fileSizeBytes);
            this.exactSize = exactSize;
            this.valid = valid;
            this.errorReason = clampString(errorReason, MAX_STRING_LEN);
        }
    }

    /**
     * Lightweight side-safe immutable descriptor for an OpenComputers RAID connected to the
     * Data Downloader's OC network.
     */
    public static final class RaidTargetInfo {

        public final String raidUuid;
        public final String label;
        public final long capacityBytes;
        public final int filledSlots;
        public final boolean ready;
        public final boolean inUseByVm;
        public final int x;
        public final int y;
        public final int z;

        public RaidTargetInfo(String raidUuid, String label, long capacityBytes, int filledSlots, boolean ready,
            boolean inUseByVm, int x, int y, int z) {
            this.raidUuid = clampString(raidUuid, MAX_TARGET_ID_LEN);
            this.label = clampString(label, MAX_RAID_LABEL_LEN);
            this.capacityBytes = Math.max(0L, capacityBytes);
            this.filledSlots = Math.max(0, Math.min(3, filledSlots));
            this.ready = ready;
            this.inUseByVm = inUseByVm;
            this.x = x;
            this.y = y;
            this.z = z;
        }
    }

    private int x;
    private int y;
    private int z;
    private String activeImage;
    private String activeTargetId;
    private String status;
    private List<DiskImageInfo> images;
    private List<RaidTargetInfo> raids;

    public PacketDataDownloaderSync() {
        this.activeImage = "";
        this.activeTargetId = "";
        this.status = "";
        this.images = Collections.emptyList();
        this.raids = Collections.emptyList();
    }

    public PacketDataDownloaderSync(int x, int y, int z, String activeImage, String status,
        List<DiskImageInfo> images) {
        this(x, y, z, activeImage, "", status, images, Collections.<RaidTargetInfo>emptyList());
    }

    public PacketDataDownloaderSync(int x, int y, int z, String activeImage, String activeTargetId, String status,
        List<DiskImageInfo> images, List<RaidTargetInfo> raids) {
        this.x = x;
        this.y = y;
        this.z = z;
        this.activeImage = clampString(activeImage, MAX_STRING_LEN);
        this.activeTargetId = clampString(activeTargetId, MAX_TARGET_ID_LEN);
        this.status = clampString(status, MAX_STRING_LEN);
        this.images = images != null ? images : Collections.<DiskImageInfo>emptyList();
        this.raids = raids != null ? raids : Collections.<RaidTargetInfo>emptyList();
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
        List<RaidTargetInfo> rawRaids = downloader.buildRaidTargetInfoList();
        int raidCount = Math.min(rawRaids.size(), MAX_RAIDS);
        List<RaidTargetInfo> raidList = raidCount > 0 ? new ArrayList<RaidTargetInfo>(rawRaids.subList(0, raidCount))
            : Collections.<RaidTargetInfo>emptyList();
        String effectiveStatus = (statusOverride != null && !statusOverride.isEmpty()) ? statusOverride
            : downloader.getLastStatus();
        return new PacketDataDownloaderSync(
            downloader.xCoord,
            downloader.yCoord,
            downloader.zCoord,
            downloader.getActiveImageName(),
            downloader.getActiveTargetId(),
            effectiveStatus,
            list,
            raidList);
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

    public String getActiveTargetId() {
        return activeTargetId;
    }

    public String getStatus() {
        return status;
    }

    public List<DiskImageInfo> getImages() {
        return images;
    }

    public List<RaidTargetInfo> getRaids() {
        return raids;
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        this.x = buf.readInt();
        this.y = buf.readInt();
        this.z = buf.readInt();
        this.activeImage = clampString(
            PacketDataDownloaderAction.readBoundedUtf8(buf, MAX_STRING_LEN),
            MAX_STRING_LEN);
        this.status = clampString(PacketDataDownloaderAction.readBoundedUtf8(buf, MAX_STRING_LEN), MAX_STRING_LEN);

        if (buf.readableBytes() < 4) {
            this.images = Collections.emptyList();
            this.activeTargetId = "";
            this.raids = Collections.emptyList();
            return;
        }
        int count = buf.readInt();
        if (count < 0) {
            count = 0;
        }
        if (count > MAX_ENTRIES) {
            count = MAX_ENTRIES;
        }
        int initCap = Math.min(count, Math.max(0, buf.readableBytes() / 16) + 1);
        List<DiskImageInfo> list = new ArrayList<DiskImageInfo>(initCap);
        for (int i = 0; i < count; i++) {
            if (!buf.isReadable()) {
                break;
            }
            String name = clampString(PacketDataDownloaderAction.readBoundedUtf8(buf, MAX_STRING_LEN), MAX_STRING_LEN);
            String badge = clampString(PacketDataDownloaderAction.readBoundedUtf8(buf, 16), 16);
            if (buf.readableBytes() < 17) {
                break;
            }
            long vSize = buf.readLong();
            long fSize = buf.readLong();
            byte flags = buf.readByte();
            boolean exact = (flags & 1) != 0;
            boolean valid = (flags & 2) != 0;
            String err = valid ? ""
                : clampString(PacketDataDownloaderAction.readBoundedUtf8(buf, MAX_STRING_LEN), MAX_STRING_LEN);
            list.add(new DiskImageInfo(name, badge, vSize, fSize, exact, valid, err));
        }
        this.images = list;

        if (!buf.isReadable()) {
            this.activeTargetId = "";
            this.raids = Collections.emptyList();
            return;
        }
        this.activeTargetId = clampString(
            PacketDataDownloaderAction.readBoundedUtf8(buf, MAX_TARGET_ID_LEN),
            MAX_TARGET_ID_LEN);

        if (buf.readableBytes() < 4) {
            this.raids = Collections.emptyList();
            return;
        }
        int raidCount = buf.readInt();
        if (raidCount < 0) {
            raidCount = 0;
        }
        if (raidCount > MAX_RAIDS) {
            raidCount = MAX_RAIDS;
        }
        int initRaidCap = Math.min(raidCount, Math.max(0, buf.readableBytes() / 20) + 1);
        List<RaidTargetInfo> raidList = new ArrayList<RaidTargetInfo>(initRaidCap);
        for (int i = 0; i < raidCount; i++) {
            if (!buf.isReadable()) {
                break;
            }
            String rUuid = clampString(
                PacketDataDownloaderAction.readBoundedUtf8(buf, MAX_TARGET_ID_LEN),
                MAX_TARGET_ID_LEN);
            String rLabel = clampString(
                PacketDataDownloaderAction.readBoundedUtf8(buf, MAX_RAID_LABEL_LEN),
                MAX_RAID_LABEL_LEN);
            if (buf.readableBytes() < 22) {
                break;
            }
            long rCap = buf.readLong();
            int rFilled = buf.readByte() & 0xFF;
            byte rFlags = buf.readByte();
            boolean rReady = (rFlags & 1) != 0;
            boolean rInUse = (rFlags & 2) != 0;
            int rx = buf.readInt();
            int ry = buf.readInt();
            int rz = buf.readInt();
            raidList.add(new RaidTargetInfo(rUuid, rLabel, rCap, rFilled, rReady, rInUse, rx, ry, rz));
        }
        this.raids = raidList;
    }

    @Override
    public void toBytes(ByteBuf buf) {
        buf.writeInt(this.x);
        buf.writeInt(this.y);
        buf.writeInt(this.z);
        ByteBufUtils.writeUTF8String(buf, clampString(this.activeImage, MAX_STRING_LEN));
        ByteBufUtils.writeUTF8String(buf, clampString(this.status, MAX_STRING_LEN));

        int count = Math.min(this.images.size(), MAX_ENTRIES);
        buf.writeInt(count);
        for (int i = 0; i < count; i++) {
            DiskImageInfo info = this.images.get(i);
            ByteBufUtils.writeUTF8String(buf, clampString(info.name, MAX_STRING_LEN));
            ByteBufUtils.writeUTF8String(buf, clampBadge(info.formatBadge));
            buf.writeLong(info.virtualSizeBytes);
            buf.writeLong(info.fileSizeBytes);
            int flags = (info.exactSize ? 1 : 0) | (info.valid ? 2 : 0);
            buf.writeByte(flags);
            if (!info.valid) {
                ByteBufUtils.writeUTF8String(buf, clampString(info.errorReason, MAX_STRING_LEN));
            }
        }

        ByteBufUtils.writeUTF8String(buf, clampString(this.activeTargetId, MAX_TARGET_ID_LEN));
        int raidCount = Math.min(this.raids.size(), MAX_RAIDS);
        buf.writeInt(raidCount);
        for (int i = 0; i < raidCount; i++) {
            RaidTargetInfo raid = this.raids.get(i);
            ByteBufUtils.writeUTF8String(buf, clampString(raid.raidUuid, MAX_TARGET_ID_LEN));
            ByteBufUtils.writeUTF8String(buf, clampString(raid.label, MAX_RAID_LABEL_LEN));
            buf.writeLong(raid.capacityBytes);
            buf.writeByte(Math.max(0, Math.min(3, raid.filledSlots)));
            int rFlags = (raid.ready ? 1 : 0) | (raid.inUseByVm ? 2 : 0);
            buf.writeByte(rFlags);
            buf.writeInt(raid.x);
            buf.writeInt(raid.y);
            buf.writeInt(raid.z);
        }
    }

    private static String clampBadge(String s) {
        if (s == null || s.isEmpty()) {
            return DiskImageFormat.UNKNOWN.getBadge();
        }
        return s.length() > 16 ? s.substring(0, 16) : s;
    }

    private static String clampString(String s, int maxLen) {
        if (s == null) {
            return "";
        }
        return s.length() > maxLen ? s.substring(0, maxLen) : s;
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
                    message.activeTargetId,
                    message.status,
                    message.images,
                    message.raids);
            }
            return null;
        }
    }
}
