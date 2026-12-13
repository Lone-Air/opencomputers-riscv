package com.ocriscv.storage;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import com.ocriscv.OcRiscVMod;

import cpw.mods.fml.common.network.ByteBufUtils;
import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import cpw.mods.fml.relauncher.Side;
import io.netty.buffer.ByteBuf;

/**
 * Server-to-client packet (discriminator ID {@value #PACKET_ID}) syncing the full target list
 * (inserted HDD + connected OC RAIDs), world-save disk usage, VM-in-use state, energy, and
 * localized status of a {@link TileEntityDataEraser}.
 *
 * <p>
 * Strictly dedicated-server safe: contains zero {@code Gui*}, {@code net.minecraft.client.*}, or
 * {@code org.lwjgl.*} imports or constant-pool references; client delivery uses reflection on
 * {@code com.ocriscv.storage.client.GuiDataEraser#handleServerState} solely on {@link Side#CLIENT}.
 */
public class PacketDataEraserState implements IMessage {

    public static final int PACKET_ID = 14;

    public static final int MAX_TARGETS = 65; // 1 local HDD + up to 64 connected RAIDs
    public static final int MAX_STRING_LEN = 256;
    public static final int MAX_ID_LEN = 64;
    public static final int MAX_LABEL_LEN = 64;

    private static final int TARGET_FLAG_IS_RAID = 1;
    private static final int TARGET_FLAG_PRESENT = 2;
    private static final int TARGET_FLAG_READY = 4;
    private static final int TARGET_FLAG_IN_USE_BY_VM = 8;

    private static final String CLIENT_GUI_CLASS = "com.ocriscv.storage.client.GuiDataEraser";

    /**
     * Lightweight side-safe immutable descriptor for an erasable target (either the local HDD
     * slot or a network-connected OpenComputers RAID).
     */
    public static final class TargetInfo {

        public final boolean isRaid;
        public final String targetId;
        public final String displayName;
        public final String label;
        public final String tierInfo;
        public final String uuid;
        public final long capacityBytes;
        public final long worldSaveBytes;
        public final int filledSlots;
        public final boolean present;
        public final boolean ready;
        public final boolean inUseByVm;
        public final int rx;
        public final int ry;
        public final int rz;

        public TargetInfo(boolean isRaid, String targetId, String displayName, String label, String tierInfo,
            String uuid, long capacityBytes, long worldSaveBytes, int filledSlots, boolean present, boolean ready,
            boolean inUseByVm, int rx, int ry, int rz) {
            this.isRaid = isRaid;
            this.targetId = clampString(targetId, MAX_ID_LEN);
            this.displayName = clampString(displayName, MAX_LABEL_LEN);
            this.label = clampString(label, MAX_LABEL_LEN);
            this.tierInfo = clampString(tierInfo, MAX_LABEL_LEN);
            this.uuid = clampString(uuid, MAX_ID_LEN);
            this.capacityBytes = Math.max(0L, capacityBytes);
            this.worldSaveBytes = Math.max(0L, worldSaveBytes);
            this.filledSlots = Math.max(0, Math.min(3, filledSlots));
            this.present = present;
            this.ready = ready;
            this.inUseByVm = inUseByVm;
            this.rx = rx;
            this.ry = ry;
            this.rz = rz;
        }
    }

    private int x;
    private int y;
    private int z;
    private int energyStored;
    private int energyCapacity;
    private boolean active;
    private String statusKey;
    private String statusArg;
    private String statusFallback;
    private List<TargetInfo> targets;

    public PacketDataEraserState() {
        this.statusKey = TileEntityDataEraser.STATUS_KEY_READY;
        this.statusArg = "";
        this.statusFallback = "Ready";
        this.targets = Collections.emptyList();
    }

    public PacketDataEraserState(int x, int y, int z, int energyStored, int energyCapacity, boolean active,
        String statusKey, String statusArg, String statusFallback, List<TargetInfo> targets) {
        this.x = x;
        this.y = y;
        this.z = z;
        this.energyStored = Math.max(0, energyStored);
        this.energyCapacity = Math.max(1, energyCapacity);
        this.active = active;
        this.statusKey = clampString(statusKey, MAX_STRING_LEN);
        this.statusArg = clampString(statusArg, MAX_STRING_LEN);
        this.statusFallback = clampString(statusFallback, MAX_STRING_LEN);
        this.targets = targets != null ? targets : Collections.<TargetInfo>emptyList();
    }

    public static PacketDataEraserState fromServer(TileEntityDataEraser eraser) {
        List<TargetInfo> rawTargets = eraser.buildTargetInfoList();
        int count = Math.min(rawTargets.size(), MAX_TARGETS);
        List<TargetInfo> clamped = count > 0 ? new ArrayList<TargetInfo>(rawTargets.subList(0, count))
            : Collections.<TargetInfo>emptyList();
        return new PacketDataEraserState(
            eraser.xCoord,
            eraser.yCoord,
            eraser.zCoord,
            (int) Math.round(eraser.getEnergyStored()),
            (int) Math.round(eraser.getEnergyCapacity()),
            eraser.isActivelyErasing(),
            eraser.getLastStatusKey(),
            eraser.getLastStatusArg(),
            eraser.getLastStatus(),
            clamped);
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

    public int getEnergyStored() {
        return energyStored;
    }

    public int getEnergyCapacity() {
        return energyCapacity;
    }

    public boolean isActive() {
        return active;
    }

    public String getStatusKey() {
        return statusKey;
    }

    public String getStatusArg() {
        return statusArg;
    }

    public String getStatusFallback() {
        return statusFallback;
    }

    public List<TargetInfo> getTargets() {
        return targets;
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        if (buf.readableBytes() < 21) {
            this.x = 0;
            this.y = 0;
            this.z = 0;
            this.energyStored = 0;
            this.energyCapacity = 1;
            this.active = false;
            this.statusKey = TileEntityDataEraser.STATUS_KEY_READY;
            this.statusArg = "";
            this.statusFallback = "Ready";
            this.targets = Collections.emptyList();
            buf.readerIndex(buf.writerIndex());
            return;
        }
        this.x = buf.readInt();
        this.y = buf.readInt();
        this.z = buf.readInt();
        this.energyStored = Math.max(0, buf.readInt());
        this.energyCapacity = Math.max(1, buf.readInt());
        this.active = buf.readByte() != 0;
        this.statusKey = clampString(PacketDataEraserAction.readBoundedUtf8(buf, MAX_STRING_LEN), MAX_STRING_LEN);
        this.statusArg = clampString(PacketDataEraserAction.readBoundedUtf8(buf, MAX_STRING_LEN), MAX_STRING_LEN);
        this.statusFallback = clampString(PacketDataEraserAction.readBoundedUtf8(buf, MAX_STRING_LEN), MAX_STRING_LEN);

        if (buf.readableBytes() < 4) {
            this.targets = Collections.emptyList();
            return;
        }
        int count = buf.readInt();
        if (count < 0) {
            count = 0;
        }
        if (count > MAX_TARGETS) {
            count = MAX_TARGETS;
        }
        int initCap = Math.min(count, Math.max(0, buf.readableBytes() / 24) + 1);
        List<TargetInfo> list = new ArrayList<TargetInfo>(initCap);
        for (int i = 0; i < count; i++) {
            if (!buf.isReadable()) {
                break;
            }
            int flags = buf.readByte() & 0xFF;
            boolean isRaid = (flags & TARGET_FLAG_IS_RAID) != 0;
            boolean present = (flags & TARGET_FLAG_PRESENT) != 0;
            boolean ready = (flags & TARGET_FLAG_READY) != 0;
            boolean inUseByVm = (flags & TARGET_FLAG_IN_USE_BY_VM) != 0;

            String targetId = clampString(PacketDataEraserAction.readBoundedUtf8(buf, MAX_ID_LEN), MAX_ID_LEN);
            String displayName = clampString(PacketDataEraserAction.readBoundedUtf8(buf, MAX_LABEL_LEN), MAX_LABEL_LEN);
            String label = clampString(PacketDataEraserAction.readBoundedUtf8(buf, MAX_LABEL_LEN), MAX_LABEL_LEN);
            String tierInfo = clampString(PacketDataEraserAction.readBoundedUtf8(buf, MAX_LABEL_LEN), MAX_LABEL_LEN);
            String uuid = clampString(PacketDataEraserAction.readBoundedUtf8(buf, MAX_ID_LEN), MAX_ID_LEN);

            if (buf.readableBytes() < 29) {
                break;
            }
            long capacityBytes = buf.readLong();
            long worldSaveBytes = buf.readLong();
            int filledSlots = buf.readByte() & 0xFF;
            int rx = buf.readInt();
            int ry = buf.readInt();
            int rz = buf.readInt();

            list.add(
                new TargetInfo(
                    isRaid,
                    targetId,
                    displayName,
                    label,
                    tierInfo,
                    uuid,
                    capacityBytes,
                    worldSaveBytes,
                    filledSlots,
                    present,
                    ready,
                    inUseByVm,
                    rx,
                    ry,
                    rz));
        }
        this.targets = list;
    }

    @Override
    public void toBytes(ByteBuf buf) {
        buf.writeInt(this.x);
        buf.writeInt(this.y);
        buf.writeInt(this.z);
        buf.writeInt(this.energyStored);
        buf.writeInt(this.energyCapacity);
        buf.writeByte(this.active ? 1 : 0);
        ByteBufUtils.writeUTF8String(buf, clampString(this.statusKey, MAX_STRING_LEN));
        ByteBufUtils.writeUTF8String(buf, clampString(this.statusArg, MAX_STRING_LEN));
        ByteBufUtils.writeUTF8String(buf, clampString(this.statusFallback, MAX_STRING_LEN));

        int count = Math.min(this.targets.size(), MAX_TARGETS);
        buf.writeInt(count);
        for (int i = 0; i < count; i++) {
            TargetInfo t = this.targets.get(i);
            int flags = (t.isRaid ? TARGET_FLAG_IS_RAID : 0) | (t.present ? TARGET_FLAG_PRESENT : 0)
                | (t.ready ? TARGET_FLAG_READY : 0)
                | (t.inUseByVm ? TARGET_FLAG_IN_USE_BY_VM : 0);
            buf.writeByte(flags);
            ByteBufUtils.writeUTF8String(buf, clampString(t.targetId, MAX_ID_LEN));
            ByteBufUtils.writeUTF8String(buf, clampString(t.displayName, MAX_LABEL_LEN));
            ByteBufUtils.writeUTF8String(buf, clampString(t.label, MAX_LABEL_LEN));
            ByteBufUtils.writeUTF8String(buf, clampString(t.tierInfo, MAX_LABEL_LEN));
            ByteBufUtils.writeUTF8String(buf, clampString(t.uuid, MAX_ID_LEN));
            buf.writeLong(t.capacityBytes);
            buf.writeLong(t.worldSaveBytes);
            buf.writeByte(Math.max(0, Math.min(3, t.filledSlots)));
            buf.writeInt(t.rx);
            buf.writeInt(t.ry);
            buf.writeInt(t.rz);
        }
    }

    private static String clampString(String s, int maxLen) {
        if (s == null) {
            return "";
        }
        return s.length() > maxLen ? s.substring(0, maxLen) : s;
    }

    public static final class Handler implements IMessageHandler<PacketDataEraserState, IMessage> {

        @Override
        public IMessage onMessage(PacketDataEraserState message, MessageContext ctx) {
            if (ctx.side == Side.CLIENT) {
                try {
                    Class<?> guiClass = Class.forName(CLIENT_GUI_CLASS);
                    Method handlerMethod = guiClass.getMethod("handleServerState", PacketDataEraserState.class);
                    handlerMethod.invoke(null, message);
                } catch (Throwable t) {
                    OcRiscVMod.LOG.warn("Failed to deliver PacketDataEraserState to GuiDataEraser", t);
                }
            }
            return null;
        }
    }
}
