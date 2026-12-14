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
 * TileEntity for {@link BlockMicrophone} ({@code ocriscv:microphone}), exposing OpenComputers
 * component {@code "riscv_microphone"} ({@link Visibility#Network}).
 *
 * <p>
 * Persists {@code gain} ({@code [0..2]}, default {@code 1.0}), {@code maxRange} ({@code [2..24]},
 * default {@code 12.0}), and {@code muted} ({@code false}) in NBT and computes smooth 3D
 * {@code cos^2} distance attenuation for nearby room-microphone speakers.
 */
public class TileEntityMicrophone extends TileEntity implements Environment {

    public static final String COMPONENT_NAME = "riscv_microphone";

    public static final float MIN_GAIN = 0.0f;
    public static final float MAX_GAIN = 2.0f;
    public static final float DEFAULT_GAIN = 1.0f;

    public static final float MIN_RANGE = 2.0f;
    public static final float MAX_RANGE = 24.0f;
    public static final float DEFAULT_RANGE = 12.0f;

    public static final double FULL_CLARITY_RADIUS = 1.5D;

    private static final String NBT_NODE = "oc:node";
    private static final String NBT_GAIN = "gain";
    private static final String NBT_MAX_RANGE = "maxRange";
    private static final String NBT_MUTED = "muted";
    private static final String NBT_ACTIVE = "active";

    private final Component micNode;
    private boolean addedToNetwork;

    private volatile float gain = DEFAULT_GAIN;
    private volatile float maxRange = DEFAULT_RANGE;
    private volatile boolean muted;
    private volatile boolean capturingActive;

    public TileEntityMicrophone() {
        Builder.NodeBuilder builder = Network.newNode(this, Visibility.Network);
        if (builder != null) {
            this.micNode = builder.withComponent(COMPONENT_NAME)
                .create();
        } else {
            this.micNode = null;
        }
    }

    /**
     * Authoritative server-side 3D distance attenuation curve for a standalone microphone:
     * <ul>
     * <li>{@code distance <= 1.5} -&gt; {@code 1.0f}</li>
     * <li>{@code 1.5 < distance < maxRange} -&gt;
     * {@code cos^2(((distance - 1.5) / (maxRange - 1.5)) * (pi / 2))}</li>
     * <li>{@code distance >= maxRange} -&gt; {@code 0.0f}</li>
     * </ul>
     */
    public static float computeDistanceAttenuation(double distance, double maxRange) {
        if (Double.isNaN(distance) || distance < 0.0D || maxRange <= FULL_CLARITY_RADIUS) {
            return (distance >= 0.0D && distance <= maxRange) ? 1.0f : 0.0f;
        }
        if (distance <= FULL_CLARITY_RADIUS) {
            return 1.0f;
        }
        if (distance >= maxRange) {
            return 0.0f;
        }
        double t = (distance - FULL_CLARITY_RADIUS) / (maxRange - FULL_CLARITY_RADIUS);
        double c = Math.cos(t * (Math.PI * 0.5D));
        return (float) (c * c);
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
        if (micNode != null) {
            micNode.remove();
        }
        addedToNetwork = false;
    }

    @Override
    public Node node() {
        return micNode;
    }

    @Override
    public void onConnect(Node node) {}

    @Override
    public void onDisconnect(Node node) {}

    @Override
    public void onMessage(Message message) {}

    public float getGain() {
        return gain;
    }

    public void setGain(float gain) {
        float clamped = clampFloat(gain, MIN_GAIN, MAX_GAIN, DEFAULT_GAIN);
        if (this.gain != clamped) {
            this.gain = clamped;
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

    public boolean isCapturingActive() {
        return capturingActive;
    }

    public void setCapturingActive(boolean active) {
        if (this.capturingActive != active) {
            this.capturingActive = active;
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
        if (micNode != null && nbt.hasKey(NBT_NODE)) {
            micNode.load(nbt.getCompoundTag(NBT_NODE));
        }
        gain = nbt.hasKey(NBT_GAIN) ? clampFloat(nbt.getFloat(NBT_GAIN), MIN_GAIN, MAX_GAIN, DEFAULT_GAIN)
            : DEFAULT_GAIN;
        maxRange = nbt.hasKey(NBT_MAX_RANGE) ? clampFloat(nbt.getFloat(NBT_MAX_RANGE), MIN_RANGE, MAX_RANGE, DEFAULT_RANGE)
            : DEFAULT_RANGE;
        muted = nbt.getBoolean(NBT_MUTED);
        capturingActive = false;
    }

    @Override
    public void writeToNBT(NBTTagCompound nbt) {
        super.writeToNBT(nbt);
        if (micNode != null) {
            NBTTagCompound nodeTag = new NBTTagCompound();
            micNode.save(nodeTag);
            nbt.setTag(NBT_NODE, nodeTag);
        }
        nbt.setFloat(NBT_GAIN, gain);
        nbt.setFloat(NBT_MAX_RANGE, maxRange);
        nbt.setBoolean(NBT_MUTED, muted);
    }

    @Override
    public Packet getDescriptionPacket() {
        NBTTagCompound tag = new NBTTagCompound();
        tag.setFloat(NBT_GAIN, gain);
        tag.setFloat(NBT_MAX_RANGE, maxRange);
        tag.setBoolean(NBT_MUTED, muted);
        tag.setBoolean(NBT_ACTIVE, capturingActive);
        return new S35PacketUpdateTileEntity(xCoord, yCoord, zCoord, 0, tag);
    }

    @Override
    @SideOnly(Side.CLIENT)
    public void onDataPacket(NetworkManager net, S35PacketUpdateTileEntity pkt) {
        NBTTagCompound tag = pkt.func_148857_g();
        if (tag == null) {
            return;
        }
        gain = tag.hasKey(NBT_GAIN) ? clampFloat(tag.getFloat(NBT_GAIN), MIN_GAIN, MAX_GAIN, DEFAULT_GAIN)
            : DEFAULT_GAIN;
        maxRange = tag.hasKey(NBT_MAX_RANGE) ? clampFloat(tag.getFloat(NBT_MAX_RANGE), MIN_RANGE, MAX_RANGE, DEFAULT_RANGE)
            : DEFAULT_RANGE;
        muted = tag.getBoolean(NBT_MUTED);
        boolean wasActive = capturingActive;
        capturingActive = tag.getBoolean(NBT_ACTIVE);
        if (wasActive != capturingActive && worldObj != null) {
            worldObj.markBlockRangeForRenderUpdate(xCoord, yCoord, zCoord, xCoord, yCoord, zCoord);
        }
    }

    // -------------------------------------------------------------------------
    // OpenComputers Component Callbacks
    // -------------------------------------------------------------------------

    @Callback(doc = "function([value:number]):number -- Gets or sets microphone gain in [0.0, 2.0].")
    public Object[] gain(Context context, Arguments args) {
        if (args != null && args.count() >= 1) {
            setGain((float) args.checkDouble(0));
        }
        return new Object[] { Float.valueOf(this.gain) };
    }

    @Callback(direct = true, doc = "function():number -- Returns microphone gain in [0.0, 2.0].")
    public Object[] getGain(Context context, Arguments args) {
        return new Object[] { Float.valueOf(this.gain) };
    }

    @Callback(doc = "function(value:number):number -- Sets microphone gain in [0.0, 2.0].")
    public Object[] setGain(Context context, Arguments args) {
        setGain((float) args.checkDouble(0));
        return new Object[] { Float.valueOf(this.gain) };
    }

    @Callback(
        doc = "function([blocks:number]):number -- Gets or sets microphone pickup maxRange in [2, 24] blocks (default 12).")
    public Object[] maxRange(Context context, Arguments args) {
        if (args != null && args.count() >= 1) {
            setMaxRange((float) args.checkDouble(0));
        }
        return new Object[] { Float.valueOf(this.maxRange) };
    }

    @Callback(direct = true, doc = "function():number -- Returns microphone pickup maxRange in blocks.")
    public Object[] getMaxRange(Context context, Arguments args) {
        return new Object[] { Float.valueOf(this.maxRange) };
    }

    @Callback(doc = "function(blocks:number):number -- Sets microphone pickup maxRange in [2, 24] blocks.")
    public Object[] setMaxRange(Context context, Arguments args) {
        setMaxRange((float) args.checkDouble(0));
        return new Object[] { Float.valueOf(this.maxRange) };
    }

    @Callback(doc = "function([muted:boolean]):boolean -- Gets or sets microphone mute state.")
    public Object[] muted(Context context, Arguments args) {
        if (args != null && args.count() >= 1) {
            setMuted(args.checkBoolean(0));
        }
        return new Object[] { Boolean.valueOf(this.muted) };
    }

    @Callback(direct = true, doc = "function():boolean -- Returns true if this microphone is muted.")
    public Object[] isMuted(Context context, Arguments args) {
        return new Object[] { Boolean.valueOf(this.muted) };
    }

    @Callback(doc = "function(muted:boolean):boolean -- Mutes or unmutes this microphone.")
    public Object[] setMuted(Context context, Arguments args) {
        setMuted(args.checkBoolean(0));
        return new Object[] { Boolean.valueOf(this.muted) };
    }

    @Callback(direct = true, doc = "function():boolean -- Returns true while this microphone is actively capturing.")
    public Object[] isActive(Context context, Arguments args) {
        return new Object[] { Boolean.valueOf(this.capturingActive && !this.muted) };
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
