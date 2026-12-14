package com.ocriscv.terminal;

import net.minecraft.entity.player.EntityPlayerMP;

import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import io.netty.buffer.ByteBuf;

/**
 * Client-to-server control packet (ID {@value SmartTerminalPackets#PACKET_ID_CONTROL}) handling
 * Smart Terminal GUI close, display mode switching ({@code AUTO / TEXT / PIXEL}), resolution
 * preset switching, full-sync request, and {@code Ctrl+Alt+Del}.
 *
 * <p>
 * Strictly dedicated-server safe.
 */
public class PacketSmartTerminalControl implements IMessage {

    public static final byte ACTION_CLOSE = 1;
    public static final byte ACTION_SET_MODE = 2;
    public static final byte ACTION_SYNC_REQUEST = 3;
    public static final byte ACTION_CTRL_ALT_DEL = 4;
    public static final byte ACTION_SET_RESOLUTION = 5;

    public static final int WIRE_BYTES = 13;

    private int sessionId;
    private byte action;
    private int arg0;
    private int arg1;
    private boolean valid;

    public PacketSmartTerminalControl() {}

    public PacketSmartTerminalControl(int sessionId, byte action, int arg0, int arg1) {
        this.sessionId = sessionId;
        this.action = action;
        this.arg0 = arg0;
        this.arg1 = arg1;
        this.valid = sessionId > 0 && action >= ACTION_CLOSE && action <= ACTION_SET_RESOLUTION;
    }

    public static PacketSmartTerminalControl close(int sessionId) {
        return new PacketSmartTerminalControl(sessionId, ACTION_CLOSE, 0, 0);
    }

    public static PacketSmartTerminalControl setMode(int sessionId, int mode) {
        return new PacketSmartTerminalControl(sessionId, ACTION_SET_MODE, mode, 0);
    }

    public static PacketSmartTerminalControl syncRequest(int sessionId) {
        return new PacketSmartTerminalControl(sessionId, ACTION_SYNC_REQUEST, 0, 0);
    }

    public static PacketSmartTerminalControl ctrlAltDel(int sessionId) {
        return new PacketSmartTerminalControl(sessionId, ACTION_CTRL_ALT_DEL, 0, 0);
    }

    public static PacketSmartTerminalControl setResolution(int sessionId, int width, int height) {
        return new PacketSmartTerminalControl(sessionId, ACTION_SET_RESOLUTION, width, height);
    }

    public int getSessionId() {
        return sessionId;
    }

    public byte getAction() {
        return action;
    }

    public int getArg0() {
        return arg0;
    }

    public int getArg1() {
        return arg1;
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
        this.action = buf.readByte();
        this.arg0 = buf.readInt();
        this.arg1 = buf.readInt();
        this.valid = this.sessionId > 0 && this.action >= ACTION_CLOSE && this.action <= ACTION_SET_RESOLUTION;
    }

    @Override
    public void toBytes(ByteBuf buf) {
        buf.writeInt(this.sessionId);
        buf.writeByte(this.action);
        buf.writeInt(this.arg0);
        buf.writeInt(this.arg1);
    }

    public static final class Handler implements IMessageHandler<PacketSmartTerminalControl, IMessage> {

        @Override
        public IMessage onMessage(PacketSmartTerminalControl message, MessageContext ctx) {
            if (message == null || !message.valid || ctx == null || ctx.getServerHandler() == null) {
                return null;
            }
            final EntityPlayerMP player = ctx.getServerHandler().playerEntity;
            if (player == null) {
                return null;
            }
            final int sid = message.sessionId;
            final byte act = message.action;
            final int a0 = message.arg0;
            final int a1 = message.arg1;
            SmartTerminalPackets.enqueueServerTask(new Runnable() {

                @Override
                public void run() {
                    SmartTerminalManager.handleControl(player, sid, act, a0, a1);
                }
            });
            return null;
        }
    }
}
