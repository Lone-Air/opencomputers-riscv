package com.ocriscv.display;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.tileentity.TileEntity;

import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import io.netty.buffer.ByteBuf;

/**
 * Client-to-server control packet allowing players interacting with {@link TileEntityScreenT4}
 * (via {@link com.ocriscv.display.client.GuiScreenT4}) to toggle display mode
 * ({@code Auto / Text / Pixel}), switch resolution presets, or re-enable multiblock
 * auto-resolution.
 *
 * <p>
 * Strictly validated on the server against the full multiblock AABB reach distance.
 */
public class PacketScreenT4Control implements IMessage {

    public static final byte ACTION_SET_MODE = 1;
    public static final byte ACTION_SET_RESOLUTION = 2;
    public static final byte ACTION_SET_AUTO_RES = 3;

    private int x;
    private int y;
    private int z;
    private byte action;
    private int arg0;
    private int arg1;

    public PacketScreenT4Control() {}

    public PacketScreenT4Control(int x, int y, int z, byte action, int arg0, int arg1) {
        this.x = x;
        this.y = y;
        this.z = z;
        this.action = action;
        this.arg0 = arg0;
        this.arg1 = arg1;
    }

    public static PacketScreenT4Control setMode(int x, int y, int z, int mode) {
        return new PacketScreenT4Control(x, y, z, ACTION_SET_MODE, mode, 0);
    }

    public static PacketScreenT4Control setResolution(int x, int y, int z, int width, int height) {
        return new PacketScreenT4Control(x, y, z, ACTION_SET_RESOLUTION, width, height);
    }

    public static PacketScreenT4Control setAutoResolution(int x, int y, int z) {
        return new PacketScreenT4Control(x, y, z, ACTION_SET_AUTO_RES, 1, 0);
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

    public byte getAction() {
        return action;
    }

    public int getArg0() {
        return arg0;
    }

    public int getArg1() {
        return arg1;
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        this.x = buf.readInt();
        this.y = buf.readInt();
        this.z = buf.readInt();
        this.action = buf.readByte();
        this.arg0 = buf.readInt();
        this.arg1 = buf.readInt();
    }

    @Override
    public void toBytes(ByteBuf buf) {
        buf.writeInt(this.x);
        buf.writeInt(this.y);
        buf.writeInt(this.z);
        buf.writeByte(this.action);
        buf.writeInt(this.arg0);
        buf.writeInt(this.arg1);
    }

    public static final class Handler implements IMessageHandler<PacketScreenT4Control, IMessage> {

        @Override
        public IMessage onMessage(PacketScreenT4Control message, MessageContext ctx) {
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
            final byte act = message.action;
            final int a0 = message.arg0;
            final int a1 = message.arg1;
            ScreenT4Packets.enqueueServerTask(new Runnable() {

                @Override
                public void run() {
                    handleOnServerThread(player, tx, ty, tz, act, a0, a1);
                }
            });
            return null;
        }

        static void handleOnServerThread(EntityPlayerMP player, int x, int y, int z, byte action, int arg0, int arg1) {
            if (player == null || player.worldObj == null || player.worldObj.isRemote || player.isDead) {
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
            origin.handlePlayerControl(player, action, arg0, arg1);
        }
    }
}
