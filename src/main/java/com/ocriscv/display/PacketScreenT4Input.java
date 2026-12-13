package com.ocriscv.display;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.tileentity.TileEntity;

import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import io.netty.buffer.ByteBuf;

/**
 * Client-to-server packet delivering keyboard, pixel-accurate mouse, scroll, and GUI lifecycle
 * events from {@link com.ocriscv.display.client.GuiScreenT4} to {@link TileEntityScreenT4}.
 *
 * <p>
 * Strictly validated on the server side (player reach &lt;= 16 blocks, loaded block, matching
 * TileEntity, coordinates clamped to active screen bounds).
 */
public class PacketScreenT4Input implements IMessage {

    public static final byte TYPE_KEY_DOWN = 1;
    public static final byte TYPE_KEY_UP = 2;
    public static final byte TYPE_MOUSE_MOVE = 3;
    public static final byte TYPE_MOUSE_DOWN = 4;
    public static final byte TYPE_MOUSE_UP = 5;
    public static final byte TYPE_MOUSE_SCROLL = 6;
    public static final byte TYPE_GUI_OPEN = 7;
    public static final byte TYPE_GUI_CLOSE = 8;
    public static final byte TYPE_RELEASE_ALL = 9;

    public static final int MOD_SHIFT = 1 << 0;
    public static final int MOD_CTRL = 1 << 1;
    public static final int MOD_ALT = 1 << 2;

    /**
     * Bit shift for keyboard modifier bits ({@link #MOD_SHIFT}/{@link #MOD_CTRL}/{@link #MOD_ALT}) in mouse packets.
     */
    public static final int MOUSE_KEY_MODS_SHIFT = 4;
    /** 3-bit mask for Shift/Ctrl/Alt modifiers after shifting right by {@link #MOUSE_KEY_MODS_SHIFT}. */
    public static final int MOUSE_KEY_MODS_MASK = 0x07;

    /** Maximum allowed player distance squared for interactive input (16 blocks). */
    public static final double MAX_INPUT_DIST_SQ = 16.0D * 16.0D;

    private int x;
    private int y;
    private int z;
    private byte eventType;
    private int arg0;
    private int arg1;
    private char typedChar;
    private byte modifiers;

    public PacketScreenT4Input() {}

    public PacketScreenT4Input(int x, int y, int z, byte eventType, int arg0, int arg1, char typedChar, int modifiers) {
        this.x = x;
        this.y = y;
        this.z = z;
        this.eventType = eventType;
        this.arg0 = arg0;
        this.arg1 = arg1;
        this.typedChar = typedChar;
        this.modifiers = (byte) (modifiers & 0xFF);
    }

    public static PacketScreenT4Input keyEvent(int x, int y, int z, boolean pressed, int lwjglKeyCode, char typedChar,
        int modifiers) {
        return new PacketScreenT4Input(
            x,
            y,
            z,
            pressed ? TYPE_KEY_DOWN : TYPE_KEY_UP,
            lwjglKeyCode,
            0,
            typedChar,
            modifiers);
    }

    public static PacketScreenT4Input mouseMove(int x, int y, int z, int px, int py) {
        return mouseMove(x, y, z, px, py, 0, 0);
    }

    public static PacketScreenT4Input mouseMove(int x, int y, int z, int px, int py, int heldButtonPlusOne) {
        return mouseMove(x, y, z, px, py, heldButtonPlusOne, 0);
    }

    public static PacketScreenT4Input mouseMove(int x, int y, int z, int px, int py, int heldButtonPlusOne,
        int keyMods) {
        int packed = (heldButtonPlusOne & 0x0F) | ((keyMods & MOUSE_KEY_MODS_MASK) << MOUSE_KEY_MODS_SHIFT);
        return new PacketScreenT4Input(x, y, z, TYPE_MOUSE_MOVE, px, py, '\0', packed);
    }

    public static PacketScreenT4Input mouseButton(int x, int y, int z, boolean pressed, int px, int py, int button) {
        return mouseButton(x, y, z, pressed, px, py, button, 0);
    }

    public static PacketScreenT4Input mouseButton(int x, int y, int z, boolean pressed, int px, int py, int button,
        int keyMods) {
        int packed = (button & 0x0F) | ((keyMods & MOUSE_KEY_MODS_MASK) << MOUSE_KEY_MODS_SHIFT);
        return new PacketScreenT4Input(x, y, z, pressed ? TYPE_MOUSE_DOWN : TYPE_MOUSE_UP, px, py, '\0', packed);
    }

    public static PacketScreenT4Input mouseScroll(int x, int y, int z, int px, int py, int delta) {
        return mouseScroll(x, y, z, px, py, delta, 0);
    }

    public static PacketScreenT4Input mouseScroll(int x, int y, int z, int px, int py, int delta, int keyMods) {
        byte clampedDelta = (byte) Math.max(-127, Math.min(127, delta));
        char packedMods = (char) (keyMods & MOUSE_KEY_MODS_MASK);
        return new PacketScreenT4Input(x, y, z, TYPE_MOUSE_SCROLL, px, py, packedMods, clampedDelta);
    }

    public static PacketScreenT4Input guiState(int x, int y, int z, boolean open) {
        return new PacketScreenT4Input(x, y, z, open ? TYPE_GUI_OPEN : TYPE_GUI_CLOSE, 0, 0, '\0', 0);
    }

    public static PacketScreenT4Input releaseAll(int x, int y, int z) {
        return new PacketScreenT4Input(x, y, z, TYPE_RELEASE_ALL, 0, 0, '\0', 0);
    }

    public int getX() {
        return this.x;
    }

    public int getY() {
        return this.y;
    }

    public int getZ() {
        return this.z;
    }

    public byte getEventType() {
        return this.eventType;
    }

    public int getArg0() {
        return this.arg0;
    }

    public int getArg1() {
        return this.arg1;
    }

    public char getTypedChar() {
        return this.typedChar;
    }

    public byte getModifiers() {
        return this.modifiers;
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        this.x = buf.readInt();
        this.y = buf.readInt();
        this.z = buf.readInt();
        this.eventType = buf.readByte();
        this.arg0 = buf.readInt();
        this.arg1 = buf.readInt();
        this.typedChar = buf.readChar();
        this.modifiers = buf.readByte();
    }

    @Override
    public void toBytes(ByteBuf buf) {
        buf.writeInt(this.x);
        buf.writeInt(this.y);
        buf.writeInt(this.z);
        buf.writeByte(this.eventType);
        buf.writeInt(this.arg0);
        buf.writeInt(this.arg1);
        buf.writeChar(this.typedChar);
        buf.writeByte(this.modifiers);
    }

    public static final class Handler implements IMessageHandler<PacketScreenT4Input, IMessage> {

        @Override
        public IMessage onMessage(PacketScreenT4Input message, MessageContext ctx) {
            if (message == null || ctx == null || ctx.getServerHandler() == null) {
                return null;
            }
            final EntityPlayerMP player = ctx.getServerHandler().playerEntity;
            if (player == null) {
                return null;
            }
            final int tx = message.x;
            final int ty = message.y;
            final int tz = message.z;
            final byte evType = message.eventType;
            final int a0 = message.arg0;
            final int a1 = message.arg1;
            final char ch = message.typedChar;
            final byte mods = message.modifiers;
            ScreenT4Packets.enqueueServerTask(new Runnable() {

                @Override
                public void run() {
                    handleOnServerThread(player, tx, ty, tz, evType, a0, a1, ch, mods);
                }
            });
            return null;
        }

        static void handleOnServerThread(EntityPlayerMP player, int x, int y, int z, byte eventType, int arg0, int arg1,
            char typedChar, byte modifiers) {
            if (player == null || player.worldObj == null || player.worldObj.isRemote) {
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
            // Always allow GUI_CLOSE and RELEASE_ALL even if player teleported/knocked back away;
            // enforce 16-block reach against full multiblock AABB for all other events.
            if (eventType != TYPE_GUI_CLOSE && eventType != TYPE_RELEASE_ALL
                && origin.getDistanceSqToMultiBlock(player.posX, player.posY, player.posZ) > MAX_INPUT_DIST_SQ) {
                return;
            }
            origin.handlePlayerInput(player, eventType, arg0, arg1, typedChar, modifiers);
        }
    }
}
