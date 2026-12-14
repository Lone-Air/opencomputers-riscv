package com.ocriscv.terminal;

import java.nio.charset.StandardCharsets;

import net.minecraft.entity.player.EntityPlayerMP;

import com.ocriscv.display.PacketScreenT4Clipboard;
import com.ocriscv.platform.Uart16550Device;

import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import io.netty.buffer.ByteBuf;

/**
 * Client-to-server clipboard paste packet (ID {@value SmartTerminalPackets#PACKET_ID_CLIPBOARD})
 * with identical bounds and anti-DoS validation to {@link PacketScreenT4Clipboard}.
 *
 * <p>
 * Strictly dedicated-server safe.
 */
public class PacketSmartTerminalClipboard implements IMessage {

    private static final int HEADER_BYTES = 4 + 1 + 4;
    private static final int FLAGS_MASK = PacketScreenT4Clipboard.FLAG_START | PacketScreenT4Clipboard.FLAG_END;

    private int sessionId;
    private byte flags;
    private String text = "";
    private boolean valid;

    public PacketSmartTerminalClipboard() {}

    public PacketSmartTerminalClipboard(int sessionId, String text, boolean start, boolean end) {
        this.sessionId = sessionId;
        this.flags = (byte) ((start ? PacketScreenT4Clipboard.FLAG_START : 0)
            | (end ? PacketScreenT4Clipboard.FLAG_END : 0));
        this.text = (text != null) ? text : "";
        this.valid = sessionId > 0 && !this.text.isEmpty();
    }

    public int getSessionId() {
        return sessionId;
    }

    public byte getFlags() {
        return flags;
    }

    public boolean isStart() {
        return (flags & PacketScreenT4Clipboard.FLAG_START) != 0;
    }

    public boolean isEnd() {
        return (flags & PacketScreenT4Clipboard.FLAG_END) != 0;
    }

    public String getText() {
        return text;
    }

    public boolean isValid() {
        return valid;
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        this.flags = 0;
        this.text = "";
        this.valid = false;
        if (buf == null || buf.readableBytes() < HEADER_BYTES) {
            return;
        }
        this.sessionId = buf.readInt();
        this.flags = (byte) (buf.readByte() & FLAGS_MASK);
        int utf8Len = buf.readInt();
        if (this.sessionId <= 0 || utf8Len <= 0
            || utf8Len > PacketScreenT4Clipboard.MAX_CHUNK_UTF8_BYTES
            || utf8Len > buf.readableBytes()) {
            return;
        }
        byte[] bytes = new byte[utf8Len];
        buf.readBytes(bytes);
        this.text = new String(bytes, StandardCharsets.UTF_8);
        this.valid = !this.text.isEmpty();
    }

    @Override
    public void toBytes(ByteBuf buf) {
        byte[] bytes = (this.text != null) ? this.text.getBytes(StandardCharsets.UTF_8) : new byte[0];
        int len = bytes.length;
        if (len > PacketScreenT4Clipboard.MAX_CHUNK_UTF8_BYTES) {
            len = Uart16550Device.truncateUtf8Boundary(bytes, PacketScreenT4Clipboard.MAX_CHUNK_UTF8_BYTES);
        }
        buf.writeInt(this.sessionId);
        buf.writeByte(this.flags & FLAGS_MASK);
        buf.writeInt(len);
        if (len > 0) {
            buf.writeBytes(bytes, 0, len);
        }
    }

    public static final class Handler implements IMessageHandler<PacketSmartTerminalClipboard, IMessage> {

        @Override
        public IMessage onMessage(PacketSmartTerminalClipboard message, MessageContext ctx) {
            if (message == null || !message.valid
                || message.text == null
                || message.text.isEmpty()
                || ctx == null
                || ctx.getServerHandler() == null) {
                return null;
            }
            final EntityPlayerMP player = ctx.getServerHandler().playerEntity;
            if (player == null) {
                return null;
            }
            final int sid = message.sessionId;
            final String payload = message.text;
            final boolean start = message.isStart();
            final boolean end = message.isEnd();
            SmartTerminalPackets.enqueueServerTask(new Runnable() {

                @Override
                public void run() {
                    SmartTerminalManager.handleClipboard(player, sid, payload, start, end);
                }
            });
            return null;
        }
    }
}
