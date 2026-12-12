package com.ocriscv.display;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.tileentity.TileEntity;

import com.ocriscv.platform.Uart16550Device;

import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import io.netty.buffer.ByteBuf;

/**
 * Client-to-server packet delivering host clipboard paste chunks from
 * {@link com.ocriscv.display.client.GuiScreenT4} to {@link TileEntityScreenT4}.
 *
 * <p>
 * Dedicated-server safe (zero client/LWJGL imports). Strictly bounds UTF-8 chunk sizes BEFORE
 * allocation in {@link #fromBytes(ByteBuf)} to prevent malformed-packet DoS, marshals execution
 * onto the server tick thread via {@link ScreenT4Packets#enqueueServerTask(Runnable)}, and enforces
 * live-player, loaded-block, and 16-block multiblock reach validation.
 */
public class PacketScreenT4Clipboard implements IMessage {

    /** Bit flag indicating the first chunk of a logical clipboard paste operation. */
    public static final byte FLAG_START = 1 << 0;
    /** Bit flag indicating the final chunk of a logical clipboard paste operation. */
    public static final byte FLAG_END = 1 << 1;

    /** Maximum UTF-8 payload size allowed in a single clipboard chunk packet (16 KiB). */
    public static final int MAX_CHUNK_UTF8_BYTES = 16384;
    /** Maximum total UTF-8 clipboard size accepted by the client (64 KiB). */
    public static final int MAX_CLIPBOARD_UTF8_BYTES = 64 * 1024;

    private static final int HEADER_BYTES = 4 + 4 + 4 + 1 + 4;
    private static final int FLAGS_MASK = FLAG_START | FLAG_END;

    private int x;
    private int y;
    private int z;
    private byte flags;
    private String text = "";
    private boolean valid;

    public PacketScreenT4Clipboard() {}

    public PacketScreenT4Clipboard(int x, int y, int z, String text, boolean start, boolean end) {
        this.x = x;
        this.y = y;
        this.z = z;
        this.flags = (byte) ((start ? FLAG_START : 0) | (end ? FLAG_END : 0));
        this.text = (text != null) ? text : "";
        this.valid = !this.text.isEmpty();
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

    public byte getFlags() {
        return flags;
    }

    public boolean isStart() {
        return (flags & FLAG_START) != 0;
    }

    public boolean isEnd() {
        return (flags & FLAG_END) != 0;
    }

    public String getText() {
        return text;
    }

    public boolean isValid() {
        return valid;
    }

    /**
     * Normalizes Windows {@code \r\n} and bare {@code \r} line endings to {@code \n}.
     */
    public static String normalizeLf(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        if (input.indexOf('\r') < 0) {
            return input;
        }
        int len = input.length();
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            char ch = input.charAt(i);
            if (ch == '\r') {
                if (i + 1 < len && input.charAt(i + 1) == '\n') {
                    i++;
                }
                sb.append('\n');
            } else {
                sb.append(ch);
            }
        }
        return sb.toString();
    }

    /**
     * Splits {@code text} into chunks whose UTF-8 encodings are each {@code <= maxChunkBytes},
     * breaking strictly on Unicode code point / surrogate pair boundaries.
     */
    public static List<String> splitUtf8Chunks(String text, int maxChunkBytes) {
        List<String> chunks = new ArrayList<String>();
        if (text == null || text.isEmpty()) {
            return chunks;
        }
        int limit = Math.max(4, maxChunkBytes);
        int len = text.length();
        int chunkStart = 0;
        int chunkBytes = 0;
        int i = 0;
        while (i < len) {
            int cp = text.codePointAt(i);
            int charCount = Character.charCount(cp);
            int cpBytes;
            if (cp <= 0x7F) {
                cpBytes = 1;
            } else if (cp <= 0x7FF) {
                cpBytes = 2;
            } else if (cp <= 0xFFFF) {
                cpBytes = 3;
            } else {
                cpBytes = 4;
            }
            if (chunkBytes + cpBytes > limit && i > chunkStart) {
                chunks.add(text.substring(chunkStart, i));
                chunkStart = i;
                chunkBytes = 0;
            }
            chunkBytes += cpBytes;
            i += charCount;
        }
        if (chunkStart < len) {
            chunks.add(text.substring(chunkStart, len));
        }
        return chunks;
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        this.flags = 0;
        this.text = "";
        this.valid = false;
        if (buf == null || buf.readableBytes() < HEADER_BYTES) {
            return;
        }
        this.x = buf.readInt();
        this.y = buf.readInt();
        this.z = buf.readInt();
        this.flags = (byte) (buf.readByte() & FLAGS_MASK);
        int utf8Len = buf.readInt();
        if (utf8Len <= 0 || utf8Len > MAX_CHUNK_UTF8_BYTES || utf8Len > buf.readableBytes()) {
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
        if (len > MAX_CHUNK_UTF8_BYTES) {
            len = Uart16550Device.truncateUtf8Boundary(bytes, MAX_CHUNK_UTF8_BYTES);
        }
        buf.writeInt(this.x);
        buf.writeInt(this.y);
        buf.writeInt(this.z);
        buf.writeByte(this.flags & FLAGS_MASK);
        buf.writeInt(len);
        if (len > 0) {
            buf.writeBytes(bytes, 0, len);
        }
    }

    public static final class Handler implements IMessageHandler<PacketScreenT4Clipboard, IMessage> {

        @Override
        public IMessage onMessage(PacketScreenT4Clipboard message, MessageContext ctx) {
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
            final int tx = message.x;
            final int ty = message.y;
            final int tz = message.z;
            final String payload = message.text;
            final boolean start = message.isStart();
            final boolean end = message.isEnd();
            ScreenT4Packets.enqueueServerTask(new Runnable() {

                @Override
                public void run() {
                    handleOnServerThread(player, tx, ty, tz, payload, start, end);
                }
            });
            return null;
        }

        static void handleOnServerThread(EntityPlayerMP player, int x, int y, int z, String text, boolean start,
            boolean end) {
            if (player == null || player.isDead || player.worldObj == null || player.worldObj.isRemote) {
                return;
            }
            if (text == null || text.isEmpty()) {
                return;
            }
            if (!player.worldObj.blockExists(x, y, z)) {
                return;
            }
            TileEntity te = player.worldObj.getTileEntity(x, y, z);
            if (!(te instanceof TileEntityScreenT4)) {
                return;
            }
            TileEntityScreenT4 origin = ((TileEntityScreenT4) te).getOrigin();
            if (origin == null || origin.isUnloadedOrInvalid()) {
                return;
            }
            if (origin.getDistanceSqToMultiBlock(player.posX, player.posY, player.posZ)
                > PacketScreenT4Input.MAX_INPUT_DIST_SQ) {
                return;
            }
            origin.handlePlayerClipboard(player, text, start, end);
        }
    }
}
