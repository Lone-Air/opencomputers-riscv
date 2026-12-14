package com.ocriscv.terminal;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import com.ocriscv.OcRiscVMod;
import com.ocriscv.display.ScreenT4Buffer;

import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import cpw.mods.fml.relauncher.Side;
import io.netty.buffer.ByteBuf;

/**
 * Server-to-client packet (ID {@value SmartTerminalPackets#PACKET_ID_OPEN}) opening, updating, or
 * cleanly closing {@code GuiSmartTerminal} on the client.
 *
 * <p>
 * Strictly dedicated-server safe (zero client or LWJGL imports). Validates string lengths before
 * allocating in {@link #fromBytes(ByteBuf)}.
 */
public class PacketSmartTerminalOpen implements IMessage {

    public static final byte FLAG_OPEN = 1 << 0;
    public static final byte FLAG_LOCAL_DIRECT = 1 << 1;
    public static final byte FLAG_VM_ACTIVE = 1 << 2;
    public static final byte FLAG_PIXEL_MODE = 1 << 3;

    public static final int MAX_STRING_BYTES = 128;

    private static final int FIXED_HEADER_BYTES = 4 + 16 + 1 + 16 + 4 + 1 + 4 + 1 + 2 + 2;

    private int sessionId;
    private UUID targetUuid = new UUID(0L, 0L);
    private byte bindMode;
    private int boundDim;
    private int boundX;
    private int boundY;
    private int boundZ;
    private int width;
    private int height;
    private byte displayMode;
    private int maxRange;
    private byte stateFlags;
    private String title = "";
    private String reasonKey = "";
    private boolean valid;

    public PacketSmartTerminalOpen() {}

    public PacketSmartTerminalOpen(int sessionId, UUID targetUuid, byte bindMode, int boundDim, int boundX, int boundY,
        int boundZ, int width, int height, int displayMode, int maxRange, boolean openFlag, boolean localDirect,
        boolean vmActive, boolean pixelModeActive, String title, String reasonKey) {
        this.sessionId = sessionId;
        this.targetUuid = (targetUuid != null) ? targetUuid : new UUID(0L, 0L);
        this.bindMode = bindMode;
        this.boundDim = boundDim;
        this.boundX = boundX;
        this.boundY = boundY;
        this.boundZ = boundZ;
        this.width = width;
        this.height = height;
        this.displayMode = (byte) (displayMode & 0xFF);
        this.maxRange = maxRange;
        byte flags = 0;
        if (openFlag) {
            flags |= FLAG_OPEN;
        }
        if (localDirect) {
            flags |= FLAG_LOCAL_DIRECT;
        }
        if (vmActive) {
            flags |= FLAG_VM_ACTIVE;
        }
        if (pixelModeActive) {
            flags |= FLAG_PIXEL_MODE;
        }
        this.stateFlags = flags;
        this.title = (title != null) ? title : "";
        this.reasonKey = (reasonKey != null) ? reasonKey : "";
        this.valid = sessionId > 0 && (!openFlag || ScreenT4Buffer.isValidResolution(width, height));
    }

    public static PacketSmartTerminalOpen close(int sessionId, UUID targetUuid, String reasonKey) {
        return new PacketSmartTerminalOpen(
            sessionId,
            targetUuid,
            ItemSmartTerminal.BIND_MODE_NONE,
            0,
            0,
            0,
            0,
            0,
            0,
            ScreenT4Buffer.MODE_AUTO,
            0,
            false,
            false,
            false,
            false,
            "",
            reasonKey);
    }

    public int getSessionId() {
        return sessionId;
    }

    public UUID getTargetUuid() {
        return targetUuid;
    }

    public byte getBindMode() {
        return bindMode;
    }

    public int getBoundDim() {
        return boundDim;
    }

    public int getBoundX() {
        return boundX;
    }

    public int getBoundY() {
        return boundY;
    }

    public int getBoundZ() {
        return boundZ;
    }

    public int getWidth() {
        return width;
    }

    public int getHeight() {
        return height;
    }

    public int getDisplayMode() {
        return displayMode & 0xFF;
    }

    public int getMaxRange() {
        return maxRange;
    }

    public boolean isOpen() {
        return (stateFlags & FLAG_OPEN) != 0;
    }

    public boolean isLocalDirect() {
        return (stateFlags & FLAG_LOCAL_DIRECT) != 0;
    }

    public boolean isVmActive() {
        return (stateFlags & FLAG_VM_ACTIVE) != 0;
    }

    public boolean isPixelModeActive() {
        return (stateFlags & FLAG_PIXEL_MODE) != 0;
    }

    public String getTitle() {
        return title;
    }

    public String getReasonKey() {
        return reasonKey;
    }

    public boolean isValid() {
        return valid;
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        this.valid = false;
        this.title = "";
        this.reasonKey = "";
        if (buf == null || buf.readableBytes() < FIXED_HEADER_BYTES) {
            return;
        }
        this.sessionId = buf.readInt();
        long msb = buf.readLong();
        long lsb = buf.readLong();
        this.targetUuid = new UUID(msb, lsb);
        this.bindMode = buf.readByte();
        this.boundDim = buf.readInt();
        this.boundX = buf.readInt();
        this.boundY = buf.readInt();
        this.boundZ = buf.readInt();
        this.width = buf.readShort() & 0xFFFF;
        this.height = buf.readShort() & 0xFFFF;
        this.displayMode = buf.readByte();
        this.maxRange = buf.readInt();
        this.stateFlags = buf.readByte();

        int titleLen = buf.readShort() & 0xFFFF;
        if (titleLen > MAX_STRING_BYTES || titleLen > buf.readableBytes()) {
            return;
        }
        if (titleLen > 0) {
            byte[] tb = new byte[titleLen];
            buf.readBytes(tb);
            this.title = new String(tb, StandardCharsets.UTF_8);
        }

        if (buf.readableBytes() < 2) {
            return;
        }
        int reasonLen = buf.readShort() & 0xFFFF;
        if (reasonLen > MAX_STRING_BYTES || reasonLen > buf.readableBytes()) {
            return;
        }
        if (reasonLen > 0) {
            byte[] rb = new byte[reasonLen];
            buf.readBytes(rb);
            this.reasonKey = new String(rb, StandardCharsets.UTF_8);
        }

        this.valid = this.sessionId > 0 && (!isOpen() || ScreenT4Buffer.isValidResolution(this.width, this.height));
    }

    @Override
    public void toBytes(ByteBuf buf) {
        buf.writeInt(this.sessionId);
        UUID id = (this.targetUuid != null) ? this.targetUuid : new UUID(0L, 0L);
        buf.writeLong(id.getMostSignificantBits());
        buf.writeLong(id.getLeastSignificantBits());
        buf.writeByte(this.bindMode);
        buf.writeInt(this.boundDim);
        buf.writeInt(this.boundX);
        buf.writeInt(this.boundY);
        buf.writeInt(this.boundZ);
        buf.writeShort(this.width & 0xFFFF);
        buf.writeShort(this.height & 0xFFFF);
        buf.writeByte(this.displayMode);
        buf.writeInt(this.maxRange);
        buf.writeByte(this.stateFlags);
        writeBoundedString(buf, this.title);
        writeBoundedString(buf, this.reasonKey);
    }

    private static void writeBoundedString(ByteBuf buf, String s) {
        byte[] bytes = (s != null && !s.isEmpty()) ? s.getBytes(StandardCharsets.UTF_8) : new byte[0];
        int len = Math.min(bytes.length, MAX_STRING_BYTES);
        buf.writeShort(len & 0xFFFF);
        if (len > 0) {
            buf.writeBytes(bytes, 0, len);
        }
    }

    public static final class Handler implements IMessageHandler<PacketSmartTerminalOpen, IMessage> {

        @Override
        public IMessage onMessage(PacketSmartTerminalOpen message, MessageContext ctx) {
            if (ctx != null && ctx.side == Side.CLIENT && message != null && message.valid && OcRiscVMod.proxy != null) {
                OcRiscVMod.proxy.handleSmartTerminalOpen(message);
            }
            return null;
        }
    }
}
