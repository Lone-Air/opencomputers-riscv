package com.ocriscv.optical.net;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import com.ocriscv.OcRiscVMod;
import com.ocriscv.optical.ServerIsoRegistry;
import com.ocriscv.optical.TileEntityOpticalDiscMaker;

import cpw.mods.fml.common.network.ByteBufUtils;
import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import cpw.mods.fml.relauncher.Side;
import io.netty.buffer.ByteBuf;

/**
 * Server-to-client packet (ID {@code 7}) syncing the server {@code .iso} catalog, selected
 * format/mode/imageId, and current status of a {@link TileEntityOpticalDiscMaker}.
 *
 * <p>
 * Strictly dedicated-server safe: contains zero {@code Gui*}, {@code net.minecraft.client.*}, or
 * {@code org.lwjgl.*} references and dispatches solely through
 * {@link com.ocriscv.CommonProxy#handleDiscMakerSync}.
 */
public class PacketDiscMakerSync implements IMessage {

    private static final int MAX_ENTRIES = 256;
    private static final int MAX_STRING_LEN = 256;

    /**
     * Lightweight side-safe immutable descriptor for a server-hosted {@code .iso} entry.
     */
    public static final class IsoInfo {

        public final String name;
        public final long sizeBytes;

        public IsoInfo(String name, long sizeBytes) {
            this.name = name != null ? name : "";
            this.sizeBytes = Math.max(0L, sizeBytes);
        }
    }

    private int x;
    private int y;
    private int z;
    private int formatId;
    private int modeId;
    private String selectedImageId;
    private String status;
    private List<IsoInfo> isos;

    public PacketDiscMakerSync() {
        this.selectedImageId = "";
        this.status = "";
        this.isos = Collections.emptyList();
    }

    public PacketDiscMakerSync(int x, int y, int z, int formatId, int modeId, String selectedImageId, String status,
        List<IsoInfo> isos) {
        this.x = x;
        this.y = y;
        this.z = z;
        this.formatId = formatId;
        this.modeId = modeId;
        this.selectedImageId = clampString(selectedImageId);
        this.status = clampString(status);
        this.isos = isos != null ? isos : Collections.<IsoInfo>emptyList();
    }

    public static PacketDiscMakerSync fromServer(TileEntityOpticalDiscMaker maker, String statusOverride) {
        List<ServerIsoRegistry.IsoEntry> raw = ServerIsoRegistry.listIsos();
        int count = Math.min(raw.size(), MAX_ENTRIES);
        List<IsoInfo> list = new ArrayList<IsoInfo>(count);
        for (int i = 0; i < count; i++) {
            ServerIsoRegistry.IsoEntry entry = raw.get(i);
            list.add(new IsoInfo(entry.name, entry.sizeBytes));
        }
        String status = (statusOverride != null && !statusOverride.isEmpty()) ? statusOverride : maker.getLastStatus();
        return new PacketDiscMakerSync(
            maker.xCoord,
            maker.yCoord,
            maker.zCoord,
            maker.getSelectedFormat()
                .getId(),
            maker.getSelectedMode()
                .getId(),
            maker.getSelectedImageId(),
            status,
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

    public int getFormatId() {
        return formatId;
    }

    public int getModeId() {
        return modeId;
    }

    public String getSelectedImageId() {
        return selectedImageId;
    }

    public String getStatus() {
        return status;
    }

    public List<IsoInfo> getIsos() {
        return isos;
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        this.x = buf.readInt();
        this.y = buf.readInt();
        this.z = buf.readInt();
        this.formatId = buf.readByte();
        this.modeId = buf.readByte();
        this.selectedImageId = clampString(ByteBufUtils.readUTF8String(buf));
        this.status = clampString(ByteBufUtils.readUTF8String(buf));

        int count = buf.readInt();
        if (count < 0) {
            count = 0;
        }
        if (count > MAX_ENTRIES) {
            count = MAX_ENTRIES;
        }
        List<IsoInfo> list = new ArrayList<IsoInfo>(count);
        for (int i = 0; i < count; i++) {
            String name = clampString(ByteBufUtils.readUTF8String(buf));
            long size = buf.readLong();
            list.add(new IsoInfo(name, size));
        }
        this.isos = list;
    }

    @Override
    public void toBytes(ByteBuf buf) {
        buf.writeInt(this.x);
        buf.writeInt(this.y);
        buf.writeInt(this.z);
        buf.writeByte(this.formatId);
        buf.writeByte(this.modeId);
        ByteBufUtils.writeUTF8String(buf, clampString(this.selectedImageId));
        ByteBufUtils.writeUTF8String(buf, clampString(this.status));

        int count = Math.min(this.isos.size(), MAX_ENTRIES);
        buf.writeInt(count);
        for (int i = 0; i < count; i++) {
            IsoInfo info = this.isos.get(i);
            ByteBufUtils.writeUTF8String(buf, clampString(info.name));
            buf.writeLong(info.sizeBytes);
        }
    }

    private static String clampString(String s) {
        if (s == null) {
            return "";
        }
        return s.length() > MAX_STRING_LEN ? s.substring(0, MAX_STRING_LEN) : s;
    }

    public static final class Handler implements IMessageHandler<PacketDiscMakerSync, IMessage> {

        @Override
        public IMessage onMessage(PacketDiscMakerSync message, MessageContext ctx) {
            if (ctx.side == Side.CLIENT && OcRiscVMod.proxy != null) {
                OcRiscVMod.proxy.handleDiscMakerSync(
                    message.x,
                    message.y,
                    message.z,
                    message.formatId,
                    message.modeId,
                    message.selectedImageId,
                    message.status,
                    message.isos);
            }
            return null;
        }
    }
}
