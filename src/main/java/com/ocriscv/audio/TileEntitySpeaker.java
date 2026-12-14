package com.ocriscv.audio;

import net.minecraft.block.Block;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.network.NetworkManager;
import net.minecraft.network.Packet;
import net.minecraft.network.play.server.S35PacketUpdateTileEntity;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.World;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;
import li.cil.oc.api.Network;
import li.cil.oc.api.detail.Builder;
import li.cil.oc.api.machine.Arguments;
import li.cil.oc.api.machine.Callback;
import li.cil.oc.api.machine.Context;
import li.cil.oc.api.network.Component;
import li.cil.oc.api.network.Environment;
import li.cil.oc.api.network.Message;
import li.cil.oc.api.network.Node;
import li.cil.oc.api.network.Visibility;

/**
 * TileEntity for {@link BlockSpeaker} ({@code ocriscv:speaker}), exposing OpenComputers component
 * {@code "riscv_speaker"} ({@link Visibility#Network}).
 *
 * <p>
 * Persists {@code volume} ({@code [0..1]}, default {@code 1.0}), {@code maxRange}
 * ({@code [4..48]}, default {@code 24.0}), and {@code muted} ({@code false}) in NBT and syncs
 * active-playing indicator state to clients for visual grille feedback.
 */
public class TileEntitySpeaker extends TileEntity implements Environment {

    public static final String COMPONENT_NAME = "riscv_speaker";

    public static final float MIN_VOLUME = 0.0f;
    public static final float MAX_VOLUME = 1.0f;
    public static final float DEFAULT_VOLUME = 1.0f;

    public static final float MIN_RANGE = 4.0f;
    public static final float MAX_RANGE = 48.0f;
    public static final float DEFAULT_RANGE = 24.0f;

    private static final String NBT_NODE = "oc:node";
    private static final String NBT_VOLUME = "volume";
    private static final String NBT_MAX_RANGE = "maxRange";
    private static final String NBT_MUTED = "muted";
    private static final String NBT_ACTIVE = "active";

    private final Component speakerNode;
    private boolean addedToNetwork;

    private volatile float volume = DEFAULT_VOLUME;
    private volatile float maxRange = DEFAULT_RANGE;
    private volatile boolean muted;
    private volatile boolean playingActive;

    public TileEntitySpeaker() {
        Builder.NodeBuilder builder = Network.newNode(this, Visibility.Network);
        if (builder != null) {
            this.speakerNode = builder.withComponent(COMPONENT_NAME)
                .create();
        } else {
            this.speakerNode = null;
        }
    }

    @Override
    public boolean shouldRefresh(Block oldBlock, Block newBlock, int oldMeta, int newMeta, World world, int x, int y,
        int z) {
        return oldBlock != newBlock;
    }

    @Override
    public void updateEntity() {
        if (worldObj == null || worldObj.isRemote) {
            return;
        }
        if (!addedToNetwork) {
            addedToNetwork = true;
            Network.joinOrCreateNetwork(this);
        }
    }

    @Override
    public void onChunkUnload() {
        super.onChunkUnload();
        teardownNetwork();
    }

    @Override
    public void invalidate() {
        super.invalidate();
        teardownNetwork();
    }

    private void teardownNetwork() {
        if (speakerNode != null) {
            speakerNode.remove();
        }
        addedToNetwork = false;
    }

    @Override
    public Node node() {
        return speakerNode;
    }

    @Override
    public void onConnect(Node node) {}

    @Override
    public void onDisconnect(Node node) {}

    @Override
    public void onMessage(Message message) {}

    public float getVolume() {
        return volume;
    }

    public void setVolume(float volume) {
        float clamped = clampFloat(volume, MIN_VOLUME, MAX_VOLUME, DEFAULT_VOLUME);
        if (this.volume != clamped) {
            this.volume = clamped;
            markDirty();
            syncToClients();
        }
    }

    public float getMaxRange() {
        return maxRange;
    }

    public void setMaxRange(float maxRange) {
        float clamped = clampFloat(maxRange, MIN_RANGE, MAX_RANGE, DEFAULT_RANGE);
        if (this.maxRange != clamped) {
            this.maxRange = clamped;
            markDirty();
            syncToClients();
        }
    }

    public boolean isMuted() {
        return muted;
    }

    public void setMuted(boolean muted) {
        if (this.muted != muted) {
            this.muted = muted;
            markDirty();
            syncToClients();
        }
    }

    public boolean isPlayingActive() {
        return playingActive;
    }

    public void setPlayingActive(boolean active) {
        if (this.playingActive != active) {
            this.playingActive = active;
            syncToClients();
        }
    }

    private void syncToClients() {
        if (worldObj != null && !worldObj.isRemote) {
            worldObj.markBlockForUpdate(xCoord, yCoord, zCoord);
            worldObj.func_147453_f(xCoord, yCoord, zCoord, getBlockType());
        }
    }

    @Override
    public void readFromNBT(NBTTagCompound nbt) {
        super.readFromNBT(nbt);
        if (speakerNode != null && nbt.hasKey(NBT_NODE)) {
            speakerNode.load(nbt.getCompoundTag(NBT_NODE));
        }
        volume = nbt.hasKey(NBT_VOLUME) ? clampFloat(nbt.getFloat(NBT_VOLUME), MIN_VOLUME, MAX_VOLUME, DEFAULT_VOLUME)
            : DEFAULT_VOLUME;
        maxRange = nbt.hasKey(NBT_MAX_RANGE) ? clampFloat(nbt.getFloat(NBT_MAX_RANGE), MIN_RANGE, MAX_RANGE, DEFAULT_RANGE)
            : DEFAULT_RANGE;
        muted = nbt.getBoolean(NBT_MUTED);
        playingActive = false;
    }

    @Override
    public void writeToNBT(NBTTagCompound nbt) {
        super.writeToNBT(nbt);
        if (speakerNode != null) {
            NBTTagCompound nodeTag = new NBTTagCompound();
            speakerNode.save(nodeTag);
            nbt.setTag(NBT_NODE, nodeTag);
        }
        nbt.setFloat(NBT_VOLUME, volume);
        nbt.setFloat(NBT_MAX_RANGE, maxRange);
        nbt.setBoolean(NBT_MUTED, muted);
    }

    @Override
    public Packet getDescriptionPacket() {
        NBTTagCompound tag = new NBTTagCompound();
        tag.setFloat(NBT_VOLUME, volume);
        tag.setFloat(NBT_MAX_RANGE, maxRange);
        tag.setBoolean(NBT_MUTED, muted);
        tag.setBoolean(NBT_ACTIVE, playingActive);
        return new S35PacketUpdateTileEntity(xCoord, yCoord, zCoord, 0, tag);
    }

    @Override
    @SideOnly(Side.CLIENT)
    public void onDataPacket(NetworkManager net, S35PacketUpdateTileEntity pkt) {
        NBTTagCompound tag = pkt.func_148857_g();
        if (tag == null) {
            return;
        }
        volume = tag.hasKey(NBT_VOLUME) ? clampFloat(tag.getFloat(NBT_VOLUME), MIN_VOLUME, MAX_VOLUME, DEFAULT_VOLUME)
            : DEFAULT_VOLUME;
        maxRange = tag.hasKey(NBT_MAX_RANGE) ? clampFloat(tag.getFloat(NBT_MAX_RANGE), MIN_RANGE, MAX_RANGE, DEFAULT_RANGE)
            : DEFAULT_RANGE;
        muted = tag.getBoolean(NBT_MUTED);
        boolean wasActive = playingActive;
        playingActive = tag.getBoolean(NBT_ACTIVE);
        if (wasActive != playingActive && worldObj != null) {
            worldObj.markBlockRangeForRenderUpdate(xCoord, yCoord, zCoord, xCoord, yCoord, zCoord);
        }
    }

    // -------------------------------------------------------------------------
    // OpenComputers Component Callbacks
    // -------------------------------------------------------------------------

    @Callback(doc = "function([value:number]):number -- Gets or sets speaker volume in [0.0, 1.0].")
    public Object[] volume(Context context, Arguments args) {
        if (args != null && args.count() >= 1) {
            setVolume((float) args.checkDouble(0));
        }
        return new Object[] { Float.valueOf(this.volume) };
    }

    @Callback(direct = true, doc = "function():number -- Returns speaker volume in [0.0, 1.0].")
    public Object[] getVolume(Context context, Arguments args) {
        return new Object[] { Float.valueOf(this.volume) };
    }

    @Callback(doc = "function(value:number):number -- Sets speaker volume in [0.0, 1.0].")
    public Object[] setVolume(Context context, Arguments args) {
        setVolume((float) args.checkDouble(0));
        return new Object[] { Float.valueOf(this.volume) };
    }

    @Callback(
        doc = "function([blocks:number]):number -- Gets or sets speaker audible maxRange in [4, 48] blocks (default 24).")
    public Object[] maxRange(Context context, Arguments args) {
        if (args != null && args.count() >= 1) {
            setMaxRange((float) args.checkDouble(0));
        }
        return new Object[] { Float.valueOf(this.maxRange) };
    }

    @Callback(direct = true, doc = "function():number -- Returns speaker maxRange in blocks.")
    public Object[] getMaxRange(Context context, Arguments args) {
        return new Object[] { Float.valueOf(this.maxRange) };
    }

    @Callback(doc = "function(blocks:number):number -- Sets speaker maxRange in [4, 48] blocks.")
    public Object[] setMaxRange(Context context, Arguments args) {
        setMaxRange((float) args.checkDouble(0));
        return new Object[] { Float.valueOf(this.maxRange) };
    }

    @Callback(doc = "function([muted:boolean]):boolean -- Gets or sets speaker mute state.")
    public Object[] muted(Context context, Arguments args) {
        if (args != null && args.count() >= 1) {
            setMuted(args.checkBoolean(0));
        }
        return new Object[] { Boolean.valueOf(this.muted) };
    }

    @Callback(direct = true, doc = "function():boolean -- Returns true if this speaker is muted.")
    public Object[] isMuted(Context context, Arguments args) {
        return new Object[] { Boolean.valueOf(this.muted) };
    }

    @Callback(doc = "function(muted:boolean):boolean -- Mutes or unmutes this speaker.")
    public Object[] setMuted(Context context, Arguments args) {
        setMuted(args.checkBoolean(0));
        return new Object[] { Boolean.valueOf(this.muted) };
    }

    @Callback(direct = true, doc = "function():boolean -- Returns true while this speaker is actively playing audio.")
    public Object[] isActive(Context context, Arguments args) {
        return new Object[] { Boolean.valueOf(this.playingActive && !this.muted) };
    }

    private static float clampFloat(float val, float min, float max, float fallback) {
        if (Float.isNaN(val) || Float.isInfinite(val)) {
            return fallback;
        }
        if (val < min) {
            return min;
        }
        if (val > max) {
            return max;
        }
        return val;
    }
}
