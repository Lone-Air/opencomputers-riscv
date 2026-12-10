package com.ocriscv.display;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.tileentity.TileEntity;

import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import io.netty.buffer.ByteBuf;

/**
 * Client-to-server packet requesting a progressive full-frame refresh for a
 * {@link TileEntityScreenT4} (sent once when the client first renders the screen in-world or opens
 * {@link com.ocriscv.display.client.GuiScreenT4}).
 */
public class PacketScreenT4SyncRequest implements IMessage {

    /** Maximum player distance squared to request in-world screen sync (64 blocks). */
    public static final double MAX_SYNC_DIST_SQ = 64.0D * 64.0D;

    private int x;
    private int y;
    private int z;
    private boolean fullSync;

    public PacketScreenT4SyncRequest() {}

    public PacketScreenT4SyncRequest(int x, int y, int z, boolean fullSync) {
        this.x = x;
        this.y = y;
        this.z = z;
        this.fullSync = fullSync;
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        this.x = buf.readInt();
        this.y = buf.readInt();
        this.z = buf.readInt();
        this.fullSync = buf.readBoolean();
    }

    @Override
    public void toBytes(ByteBuf buf) {
        buf.writeInt(this.x);
        buf.writeInt(this.y);
        buf.writeInt(this.z);
        buf.writeBoolean(this.fullSync);
    }

    public static final class Handler implements IMessageHandler<PacketScreenT4SyncRequest, IMessage> {

        @Override
        public IMessage onMessage(PacketScreenT4SyncRequest message, MessageContext ctx) {
            EntityPlayerMP player = ctx.getServerHandler().playerEntity;
            if (player == null || player.worldObj == null) {
                return null;
            }
            if (!player.worldObj.blockExists(message.x, message.y, message.z)) {
                return null;
            }
            TileEntity te = player.worldObj.getTileEntity(message.x, message.y, message.z);
            if (!(te instanceof TileEntityScreenT4)) {
                return null;
            }
            TileEntityScreenT4 origin = ((TileEntityScreenT4) te).getOrigin();
            if (origin == null || origin.isInvalid()) {
                return null;
            }
            if (origin.getDistanceSqToMultiBlock(player.posX, player.posY, player.posZ) > MAX_SYNC_DIST_SQ) {
                return null;
            }
            if (message.fullSync) {
                origin.requestPlayerFullSync(player);
            }
            return null;
        }
    }
}
