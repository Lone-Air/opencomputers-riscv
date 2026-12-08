package com.ocriscv.optical.net;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import com.ocriscv.optical.ServerIsoRegistry;
import com.ocriscv.optical.gui.GuiOpticalBurner;

import cpw.mods.fml.common.network.ByteBufUtils;
import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;
import io.netty.buffer.ByteBuf;

/**
 * Server-to-client packet delivering the available server {@code .iso} file list and current burner status message
 * to the Optical Burner GUI.
 */
public class PacketIsoListSync implements IMessage {

    private static final int MAX_ENTRIES = 256;
    private static final int MAX_STRING_LEN = 256;

    /**
     * Lightweight client-safe immutable descriptor for a server-hosted ISO entry.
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
    private List<IsoInfo> isos;
    private String status;

    public PacketIsoListSync() {
        this.isos = Collections.emptyList();
        this.status = "";
    }

    public PacketIsoListSync(int x, int y, int z, List<IsoInfo> isos, String status) {
        this.x = x;
        this.y = y;
        this.z = z;
        this.isos = isos != null ? isos : Collections.<IsoInfo>emptyList();
        this.status = status != null ? status : "";
    }

    public static PacketIsoListSync fromServer(int x, int y, int z, String status) {
        List<ServerIsoRegistry.IsoEntry> raw = ServerIsoRegistry.listIsos();
        int count = Math.min(raw.size(), MAX_ENTRIES);
        List<IsoInfo> list = new ArrayList<IsoInfo>(count);
        for (int i = 0; i < count; i++) {
            ServerIsoRegistry.IsoEntry entry = raw.get(i);
            list.add(new IsoInfo(entry.name, entry.sizeBytes));
        }
        return new PacketIsoListSync(x, y, z, list, status);
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        this.x = buf.readInt();
        this.y = buf.readInt();
        this.z = buf.readInt();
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
        this.status = clampString(ByteBufUtils.readUTF8String(buf));
    }

    @Override
    public void toBytes(ByteBuf buf) {
        buf.writeInt(this.x);
        buf.writeInt(this.y);
        buf.writeInt(this.z);
        int count = Math.min(this.isos.size(), MAX_ENTRIES);
        buf.writeInt(count);
        for (int i = 0; i < count; i++) {
            IsoInfo info = this.isos.get(i);
            ByteBufUtils.writeUTF8String(buf, clampString(info.name));
            buf.writeLong(info.sizeBytes);
        }
        ByteBufUtils.writeUTF8String(buf, clampString(this.status));
    }

    private static String clampString(String s) {
        if (s == null) {
            return "";
        }
        return s.length() > MAX_STRING_LEN ? s.substring(0, MAX_STRING_LEN) : s;
    }

    public static final class Handler implements IMessageHandler<PacketIsoListSync, IMessage> {

        @Override
        public IMessage onMessage(PacketIsoListSync message, MessageContext ctx) {
            if (ctx.side == Side.CLIENT) {
                handleClient(message);
            }
            return null;
        }

        @SideOnly(Side.CLIENT)
        private static void handleClient(PacketIsoListSync message) {
            GuiOpticalBurner.handleIsoListSync(message.x, message.y, message.z, message.isos, message.status);
        }
    }
}
