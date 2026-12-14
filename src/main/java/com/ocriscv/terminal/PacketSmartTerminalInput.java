package com.ocriscv.terminal;

import net.minecraft.entity.player.EntityPlayerMP;

import com.ocriscv.display.PacketScreenT4Input;

import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import io.netty.buffer.ByteBuf;

/**
 * Client-to-server packet (ID {@value SmartTerminalPackets#PACKET_ID_INPUT}) delivering keyboard,
 * pixel-accurate mouse, scroll, and release-all events from {@code GuiSmartTerminal} onto the
 * Minecraft server tick thread into the bound {@link com.ocriscv.display.IScreenT4Host}.
 *
 * <p>
 * Reuses {@link PacketScreenT4Input} event type and modifier bit constants. Strictly
 * dedicated-server safe.
 */
public class PacketSmartTerminalInput implements IMessage {

    public static final int WIRE_BYTES = 16;

    private int sessionId;
    private byte eventType;
    private int arg0;
    private int arg1;
    private char typedChar;
    private byte modifiers;
    private boolean valid;

    public PacketSmartTerminalInput() {}

    public PacketSmartTerminalInput(int sessionId, byte eventType, int arg0, int arg1, char typedChar, int modifiers) {
        this.sessionId = sessionId;
        this.eventType = eventType;
        this.arg0 = arg0;
        this.arg1 = arg1;
        this.typedChar = typedChar;
        this.modifiers = (byte) (modifiers & 0xFF);
        this.valid = sessionId > 0;
    }

    public static PacketSmartTerminalInput keyEvent(int sessionId, boolean pressed, int lwjglKeyCode, char typedChar,
        int modifiers) {
        return new PacketSmartTerminalInput(
            sessionId,
            pressed ? PacketScreenT4Input.TYPE_KEY_DOWN : PacketScreenT4Input.TYPE_KEY_UP,
            lwjglKeyCode,
            0,
            typedChar,
            modifiers);
    }

    public static PacketSmartTerminalInput mouseMove(int sessionId, int px, int py, int heldButtonPlusOne,
        int keyMods) {
        int packed = (heldButtonPlusOne & 0x0F)
            | ((keyMods & PacketScreenT4Input.MOUSE_KEY_MODS_MASK) << PacketScreenT4Input.MOUSE_KEY_MODS_SHIFT);
        return new PacketSmartTerminalInput(sessionId, PacketScreenT4Input.TYPE_MOUSE_MOVE, px, py, '\0', packed);
    }

    public static PacketSmartTerminalInput mouseButton(int sessionId, boolean pressed, int px, int py, int button,
        int keyMods) {
        int packed = (button & 0x0F)
            | ((keyMods & PacketScreenT4Input.MOUSE_KEY_MODS_MASK) << PacketScreenT4Input.MOUSE_KEY_MODS_SHIFT);
        return new PacketSmartTerminalInput(
            sessionId,
            pressed ? PacketScreenT4Input.TYPE_MOUSE_DOWN : PacketScreenT4Input.TYPE_MOUSE_UP,
            px,
            py,
            '\0',
            packed);
    }

    public static PacketSmartTerminalInput mouseScroll(int sessionId, int px, int py, int delta, int keyMods) {
        byte clampedDelta = (byte) Math.max(-127, Math.min(127, delta));
        char packedMods = (char) (keyMods & PacketScreenT4Input.MOUSE_KEY_MODS_MASK);
        return new PacketSmartTerminalInput(
            sessionId,
            PacketScreenT4Input.TYPE_MOUSE_SCROLL,
            px,
            py,
            packedMods,
            clampedDelta);
    }

    public static PacketSmartTerminalInput releaseAll(int sessionId) {
        return new PacketSmartTerminalInput(sessionId, PacketScreenT4Input.TYPE_RELEASE_ALL, 0, 0, '\0', 0);
    }

    public int getSessionId() {
        return sessionId;
    }

    public byte getEventType() {
        return eventType;
    }

    public int getArg0() {
        return arg0;
    }

    public int getArg1() {
        return arg1;
    }

    public char getTypedChar() {
        return typedChar;
    }

    public byte getModifiers() {
        return modifiers;
    }

    public boolean isValid() {
        return valid;
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        this.valid = false;
        if (buf == null || buf.readableBytes() < WIRE_BYTES) {
            return;
        }
        this.sessionId = buf.readInt();
        this.eventType = buf.readByte();
        this.arg0 = buf.readInt();
        this.arg1 = buf.readInt();
        this.typedChar = buf.readChar();
        this.modifiers = buf.readByte();
        this.valid = this.sessionId > 0;
    }

    @Override
    public void toBytes(ByteBuf buf) {
        buf.writeInt(this.sessionId);
        buf.writeByte(this.eventType);
        buf.writeInt(this.arg0);
        buf.writeInt(this.arg1);
        buf.writeChar(this.typedChar);
        buf.writeByte(this.modifiers);
    }

    public static final class Handler implements IMessageHandler<PacketSmartTerminalInput, IMessage> {

        @Override
        public IMessage onMessage(PacketSmartTerminalInput message, MessageContext ctx) {
            if (message == null || !message.valid || ctx == null || ctx.getServerHandler() == null) {
                return null;
            }
            final EntityPlayerMP player = ctx.getServerHandler().playerEntity;
            if (player == null) {
                return null;
            }
            final int sid = message.sessionId;
            final byte evType = message.eventType;
            final int a0 = message.arg0;
            final int a1 = message.arg1;
            final char ch = message.typedChar;
            final byte mods = message.modifiers;
            SmartTerminalPackets.enqueueServerTask(new Runnable() {

                @Override
                public void run() {
                    SmartTerminalManager.handleInput(player, sid, evType, a0, a1, ch, mods);
                }
            });
            return null;
        }
    }
}
