package com.ocriscv.net;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;

import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.network.NetworkManager;
import net.minecraft.network.play.server.S35PacketUpdateTileEntity;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.World;
import net.minecraftforge.common.util.Constants;
import net.minecraftforge.common.util.ForgeDirection;

import com.ocriscv.CommonProxy;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;
import li.cil.oc.api.API;
import li.cil.oc.api.Network;
import li.cil.oc.api.network.Environment;
import li.cil.oc.api.network.Message;
import li.cil.oc.api.network.Node;
import li.cil.oc.api.network.Packet;
import li.cil.oc.api.network.SidedEnvironment;
import li.cil.oc.api.network.Visibility;

/**
 * Unified multi-part TileEntity hosting up to {@value NetworkConduitGeometry#MAX_CABLE_CHANNELS}
 * independent {@link CableChannel}s and up to {@value NetworkConduitGeometry#MAX_JACK_PORTS}
 * independent component-isolating {@link JackPort}s inside a single 1x1x1 block.
 *
 * <p>
 * Key invariants:
 * <ul>
 * <li>Implements {@link SidedEnvironment} (and NOT {@link Environment}): when an adjacent block is
 * another {@code TileEntityNetworkConduit}, {@link #sidedNode(ForgeDirection)} returns {@code null}
 * and {@link #canConnect(ForgeDirection)} returns {@code false} so OpenComputers' automatic
 * {@code Network.joinOrCreateNetwork()} never short-circuits parallel cables across blocks.
 * Matching {@code (face, q) <-> (face.opposite, q)} ports are explicitly wired in
 * {@link #syncConnections()}.</li>
 * <li>Each {@link JackPort} holds two separate {@link Visibility#Network} non-component nodes
 * ({@code outerNode} and {@code innerNode}) that are NEVER {@code Node.connect()}'d. Only
 * {@code "network.message"} ({@link Packet}) frames are coupled across them without decrementing
 * {@code ttl}, guarded by a per-thread visited-set and max-hop limit of {@value #MAX_JACK_HOPS} to
 * guarantee zero component-limit bleeding and stack-overflow safety on jack-only loops.</li>
 * <li>{@link #canUpdate()} returns {@code false}; post-chunk-load initialization runs once via a
 * lightweight server-tick queue ({@link #drainPendingInits()}) for 0 ms/tick steady-state cost.</li>
 * </ul>
 *
 * <p>
 * Strictly dedicated-server safe (zero client or LWJGL imports).
 */
public class TileEntityNetworkConduit extends TileEntity implements SidedEnvironment {

    public static final int MAX_JACK_HOPS = 16;
    private static final String MSG_NETWORK_MESSAGE = "network.message";

    private static final String NBT_CHANNELS = "channels";
    private static final String NBT_JACKS = "jacks";
    private static final String NBT_FACE_MASK = "faceMask";
    private static final String NBT_OCT_MASK = "octMask";
    private static final String NBT_EDGE_MASK = "edgeMask";
    private static final String NBT_COLOR = "color";
    private static final String NBT_NODE = "node";
    private static final String NBT_PORT_ID = "portId";
    private static final String NBT_LINKED = "linked";
    private static final String NBT_OUTER_NODE = "outerNode";
    private static final String NBT_INNER_NODE = "innerNode";
    private static final String NBT_EXT_CONN_MASK = "extConnMask";

    private static final ConcurrentLinkedQueue<TileEntityNetworkConduit> PENDING_INITS = new ConcurrentLinkedQueue<TileEntityNetworkConduit>();

    /** Result of attempting to add or bend a cable channel inside this conduit block. */
    public enum PlacementOutcome {
        ADDED_NEW,
        MODIFIED_EXISTING,
        FAILED
    }

    /** Action classification for Wire Cutter operations and RED/GREEN wireframe highlights. */
    public enum WireCutterActionKind {
        NONE,
        CUT,
        CONNECT
    }

    /** Immutable read-only preview of a Wire Cutter operation (action kind + highlighted boxes). */
    public static final class WireCutterPreview {

        public static final WireCutterPreview EMPTY = new WireCutterPreview(
            WireCutterActionKind.NONE,
            Collections.<NetworkConduitGeometry.Box>emptyList());

        public final WireCutterActionKind kind;
        public final List<NetworkConduitGeometry.Box> boxes;

        public WireCutterPreview(WireCutterActionKind kind, List<NetworkConduitGeometry.Box> boxes) {
            this.kind = (kind != null) ? kind : WireCutterActionKind.NONE;
            this.boxes = (boxes != null) ? boxes : Collections.<NetworkConduitGeometry.Box>emptyList();
        }

        public boolean isValid() {
            return kind != WireCutterActionKind.NONE && !boxes.isEmpty();
        }
    }

    private static final class ForwardGuard {

        final IdentityHashMap<JackPort, Boolean> visited = new IdentityHashMap<JackPort, Boolean>();
        int depth;
    }

    private static final ThreadLocal<ForwardGuard> FORWARD_GUARD = new ThreadLocal<ForwardGuard>() {

        @Override
        protected ForwardGuard initialValue() {
            return new ForwardGuard();
        }
    };

    /**
     * Independent cable run occupying a disjoint subset of the 8 octants with its own private
     * {@link Visibility#None} OC network node.
     */
    public static final class CableChannel {

        public int facePortMask;
        public byte octantMask;
        public short internalEdgeMask;
        public byte color;
        private Node node;
        private NBTTagCompound pendingNodeNbt;

        private final Environment env = new Environment() {

            @Override
            public Node node() {
                return node;
            }

            @Override
            public void onConnect(Node other) {}

            @Override
            public void onDisconnect(Node other) {}

            @Override
            public void onMessage(Message message) {}
        };

        public CableChannel(int facePortMask, byte octantMask, byte color) {
            this(
                facePortMask,
                octantMask,
                (short) NetworkConduitGeometry.defaultInternalEdgesForOctants(octantMask & 0xFF),
                color);
        }

        public CableChannel(int facePortMask, byte octantMask, short internalEdgeMask, byte color) {
            this.facePortMask = facePortMask & 0x00FF_FFFF;
            this.octantMask = octantMask;
            this.internalEdgeMask = (short) sanitizeInternalEdges(octantMask & 0xFF, internalEdgeMask);
            this.color = (byte) (color & 15);
        }

        public Node getNode() {
            return node;
        }

        public String getNodeAddress() {
            if (node != null && node.address() != null) {
                return node.address();
            }
            if (pendingNodeNbt != null && pendingNodeNbt.hasKey("address")) {
                return pendingNodeNbt.getString("address");
            }
            return null;
        }

        void ensureNodeCreated() {
            if (node != null || API.network == null) {
                return;
            }
            Node created = Network.newNode(env, Visibility.None)
                .create();
            if (created == null) {
                return;
            }
            if (pendingNodeNbt != null) {
                created.load(pendingNodeNbt);
                pendingNodeNbt = null;
            }
            node = created;
            Network.joinNewNetwork(node);
        }

        void disposeNode() {
            if (node != null) {
                NBTTagCompound saved = new NBTTagCompound();
                node.save(saved);
                pendingNodeNbt = saved;
                node.remove();
                node = null;
            }
        }

        void writeToNBT(NBTTagCompound tag, boolean includeNode) {
            tag.setInteger(NBT_FACE_MASK, facePortMask & 0x00FF_FFFF);
            tag.setByte(NBT_OCT_MASK, octantMask);
            tag.setShort(
                NBT_EDGE_MASK,
                (short) (internalEdgeMask & NetworkConduitGeometry.ALL_INTERNAL_EDGES_MASK));
            tag.setByte(NBT_COLOR, (byte) (color & 15));
            if (includeNode) {
                if (node != null) {
                    NBTTagCompound nodeTag = new NBTTagCompound();
                    node.save(nodeTag);
                    tag.setTag(NBT_NODE, nodeTag);
                } else if (pendingNodeNbt != null) {
                    tag.setTag(NBT_NODE, pendingNodeNbt.copy());
                }
            }
        }

        static CableChannel readFromNBT(NBTTagCompound tag, boolean includeNode) {
            int fMask = tag.getInteger(NBT_FACE_MASK) & 0x00FF_FFFF;
            byte oMask = tag.getByte(NBT_OCT_MASK);
            short eMask = tag.hasKey(NBT_EDGE_MASK)
                ? (short) sanitizeInternalEdges(oMask & 0xFF, tag.getShort(NBT_EDGE_MASK))
                : (short) NetworkConduitGeometry.defaultInternalEdgesForOctants(oMask & 0xFF);
            byte col = tag.hasKey(NBT_COLOR) ? (byte) (tag.getByte(NBT_COLOR) & 15)
                : NetworkConduitGeometry.DEFAULT_CABLE_COLOR;
            CableChannel ch = new CableChannel(fMask, oMask, eMask, col);
            if (includeNode && tag.hasKey(NBT_NODE, Constants.NBT.TAG_COMPOUND)) {
                ch.pendingNodeNbt = (NBTTagCompound) tag.getCompoundTag(NBT_NODE)
                    .copy();
            }
            return ch;
        }
    }

    /**
     * Component-isolating RJ45 network jack mounted flush at a face quadrant {@code portId (0..23)}.
     * Bridges ONLY {@code "network.message"} ({@link Packet}) between {@code outerNode} and
     * {@code innerNode} without decrementing {@code ttl} and without joining their OC component
     * graphs.
     */
    public final class JackPort {

        public final byte portId;
        private Node outerNode;
        private Node innerNode;
        private NBTTagCompound pendingOuterNbt;
        private NBTTagCompound pendingInnerNbt;
        public boolean linked;

        private final Environment outerEnv = new Environment() {

            @Override
            public Node node() {
                return outerNode;
            }

            @Override
            public void onConnect(Node other) {
                refreshLinkStateFromCallback();
            }

            @Override
            public void onDisconnect(Node other) {
                refreshLinkStateFromCallback();
            }

            @Override
            public void onMessage(Message message) {
                forwardNetworkMessage(message, true);
            }
        };

        private final Environment innerEnv = new Environment() {

            @Override
            public Node node() {
                return innerNode;
            }

            @Override
            public void onConnect(Node other) {
                refreshLinkStateFromCallback();
            }

            @Override
            public void onDisconnect(Node other) {
                refreshLinkStateFromCallback();
            }

            @Override
            public void onMessage(Message message) {
                forwardNetworkMessage(message, false);
            }
        };

        public JackPort(byte portId) {
            this.portId = portId;
        }

        public int getPortId() {
            return portId & 0xFF;
        }

        public ForgeDirection getFace() {
            return NetworkConduitGeometry.faceOfPort(getPortId());
        }

        public int getQuadrant() {
            return NetworkConduitGeometry.quadrantOfPort(getPortId());
        }

        public Node getOuterNode() {
            return outerNode;
        }

        public Node getInnerNode() {
            return innerNode;
        }

        public String getOuterAddress() {
            if (outerNode != null && outerNode.address() != null) {
                return outerNode.address();
            }
            if (pendingOuterNbt != null && pendingOuterNbt.hasKey("address")) {
                return pendingOuterNbt.getString("address");
            }
            return null;
        }

        public String getInnerAddress() {
            if (innerNode != null && innerNode.address() != null) {
                return innerNode.address();
            }
            if (pendingInnerNbt != null && pendingInnerNbt.hasKey("address")) {
                return pendingInnerNbt.getString("address");
            }
            return null;
        }

        void ensureNodesCreated() {
            if (API.network == null) {
                return;
            }
            if (outerNode == null) {
                Node created = Network.newNode(outerEnv, Visibility.Network)
                    .create();
                if (created != null) {
                    if (pendingOuterNbt != null) {
                        created.load(pendingOuterNbt);
                        pendingOuterNbt = null;
                    }
                    outerNode = created;
                    Network.joinNewNetwork(outerNode);
                }
            }
            if (innerNode == null) {
                Node created = Network.newNode(innerEnv, Visibility.Network)
                    .create();
                if (created != null) {
                    if (pendingInnerNbt != null) {
                        created.load(pendingInnerNbt);
                        pendingInnerNbt = null;
                    }
                    innerNode = created;
                    Network.joinNewNetwork(innerNode);
                }
            }
        }

        void disposeNodes() {
            if (outerNode != null) {
                NBTTagCompound saved = new NBTTagCompound();
                outerNode.save(saved);
                pendingOuterNbt = saved;
                outerNode.remove();
                outerNode = null;
            }
            if (innerNode != null) {
                NBTTagCompound saved = new NBTTagCompound();
                innerNode.save(saved);
                pendingInnerNbt = saved;
                innerNode.remove();
                innerNode = null;
            }
            linked = false;
        }

        private void forwardNetworkMessage(Message message, boolean fromOuter) {
            if (message == null || !MSG_NETWORK_MESSAGE.equals(message.name())) {
                return;
            }
            Node src = message.source();
            if (src == outerNode || src == innerNode) {
                return;
            }
            Object[] data = message.data();
            if (data == null || data.length < 1 || !(data[0] instanceof Packet)) {
                return;
            }
            Node target = fromOuter ? innerNode : outerNode;
            if (target == null || target.network() == null) {
                return;
            }
            Packet packet = (Packet) data[0];
            ForwardGuard guard = FORWARD_GUARD.get();
            if (guard.depth >= MAX_JACK_HOPS || guard.visited.containsKey(this)) {
                return;
            }
            guard.visited.put(this, Boolean.TRUE);
            guard.depth++;
            try {
                if (data.length >= 2) {
                    target.sendToReachable(MSG_NETWORK_MESSAGE, data);
                } else {
                    target.sendToReachable(MSG_NETWORK_MESSAGE, packet);
                }
            } finally {
                guard.depth--;
                guard.visited.remove(this);
            }
        }

        private void refreshLinkStateFromCallback() {
            if (worldObj == null || worldObj.isRemote || syncingConnections) {
                return;
            }
            boolean nowLinked = computeLinkedState();
            if (nowLinked != linked) {
                linked = nowLinked;
                markDirty();
                worldObj.markBlockForUpdate(xCoord, yCoord, zCoord);
            }
        }

        boolean computeLinkedState() {
            return hasAnyNeighbor(outerNode) && hasAnyNeighbor(innerNode);
        }

        void writeToNBT(NBTTagCompound tag, boolean includeNodes) {
            tag.setByte(NBT_PORT_ID, portId);
            tag.setBoolean(NBT_LINKED, linked);
            if (includeNodes) {
                if (outerNode != null) {
                    NBTTagCompound outTag = new NBTTagCompound();
                    outerNode.save(outTag);
                    tag.setTag(NBT_OUTER_NODE, outTag);
                } else if (pendingOuterNbt != null) {
                    tag.setTag(NBT_OUTER_NODE, pendingOuterNbt.copy());
                }
                if (innerNode != null) {
                    NBTTagCompound inTag = new NBTTagCompound();
                    innerNode.save(inTag);
                    tag.setTag(NBT_INNER_NODE, inTag);
                } else if (pendingInnerNbt != null) {
                    tag.setTag(NBT_INNER_NODE, pendingInnerNbt.copy());
                }
            }
        }

        void loadNodesFromNBT(NBTTagCompound tag) {
            if (tag.hasKey(NBT_OUTER_NODE, Constants.NBT.TAG_COMPOUND)) {
                pendingOuterNbt = (NBTTagCompound) tag.getCompoundTag(NBT_OUTER_NODE)
                    .copy();
            }
            if (tag.hasKey(NBT_INNER_NODE, Constants.NBT.TAG_COMPOUND)) {
                pendingInnerNbt = (NBTTagCompound) tag.getCompoundTag(NBT_INNER_NODE)
                    .copy();
            }
        }
    }

    private final List<CableChannel> channels = new ArrayList<CableChannel>(4);
    private final JackPort[] jacks = new JackPort[NetworkConduitGeometry.MAX_JACK_PORTS];
    private int externalConnectedPortMask;
    private boolean initializedOnServer;
    private boolean syncingConnections;

    /** Drains one-shot post-chunk-load conduit initializations on {@code ServerTickEvent.Phase.END}. */
    public static void drainPendingInits() {
        TileEntityNetworkConduit te;
        while ((te = PENDING_INITS.poll()) != null) {
            if (te.isInvalid() || te.worldObj == null || te.worldObj.isRemote) {
                continue;
            }
            if (!te.worldObj.blockExists(te.xCoord, te.yCoord, te.zCoord)) {
                continue;
            }
            if (te.worldObj.getTileEntity(te.xCoord, te.yCoord, te.zCoord) != te) {
                continue;
            }
            te.ensureInitializedAndSynced();
        }
    }

    /** Clears pending server init queue (called on server stop / unit test teardown). */
    public static void clearPendingInits() {
        PENDING_INITS.clear();
    }

    @Override
    public boolean canUpdate() {
        return false;
    }

    @Override
    public void validate() {
        super.validate();
        if (worldObj != null && !worldObj.isRemote) {
            PENDING_INITS.offer(this);
        }
    }

    @Override
    public void invalidate() {
        super.invalidate();
        disposeAllNodes();
    }

    @Override
    public void onChunkUnload() {
        super.onChunkUnload();
        disposeAllNodes();
    }

    public void disposeAllNodes() {
        initializedOnServer = false;
        for (int i = 0; i < channels.size(); i++) {
            channels.get(i)
                .disposeNode();
        }
        for (int p = 0; p < jacks.length; p++) {
            if (jacks[p] != null) {
                jacks[p].disposeNodes();
            }
        }
    }

    public void ensureNodesCreated() {
        if (API.network == null) {
            return;
        }
        for (int i = 0; i < channels.size(); i++) {
            channels.get(i)
                .ensureNodeCreated();
        }
        for (int p = 0; p < jacks.length; p++) {
            if (jacks[p] != null) {
                jacks[p].ensureNodesCreated();
            }
        }
    }

    public void ensureInitializedAndSynced() {
        if (worldObj != null && worldObj.isRemote) {
            return;
        }
        initializedOnServer = true;
        ensureNodesCreated();
        syncConnections();
    }

    public boolean isInitializedOnServer() {
        return initializedOnServer;
    }

    // -------------------------------------------------------------------------
    // Queries
    // -------------------------------------------------------------------------

    public List<CableChannel> getChannels() {
        return Collections.unmodifiableList(channels);
    }

    public int getChannelCount() {
        return channels.size();
    }

    public CableChannel getChannel(int index) {
        if (index < 0 || index >= channels.size()) {
            return null;
        }
        return channels.get(index);
    }

    public JackPort getJack(int portId) {
        if (portId < 0 || portId >= jacks.length) {
            return null;
        }
        return jacks[portId];
    }

    public int getJackCount() {
        int count = 0;
        for (int p = 0; p < jacks.length; p++) {
            if (jacks[p] != null) {
                count++;
            }
        }
        return count;
    }

    public int getJackPortMask() {
        int mask = 0;
        for (int p = 0; p < jacks.length; p++) {
            if (jacks[p] != null) {
                mask |= (1 << p);
            }
        }
        return mask;
    }

    public int getExternalConnectedPortMask() {
        return externalConnectedPortMask;
    }

    public boolean isEmpty() {
        return channels.isEmpty() && getJackCount() == 0;
    }

    public int getOccupiedOctantMask() {
        int mask = 0;
        for (int i = 0; i < channels.size(); i++) {
            mask |= (channels.get(i).octantMask & 0xFF);
        }
        return mask;
    }

    public CableChannel findChannelForOctant(int octant) {
        int bit = NetworkConduitGeometry.octantBit(octant);
        for (int i = 0; i < channels.size(); i++) {
            CableChannel ch = channels.get(i);
            if ((ch.octantMask & bit) != 0) {
                return ch;
            }
        }
        return null;
    }

    public CableChannel findChannelForPort(int portId) {
        int bit = NetworkConduitGeometry.portBit(portId);
        for (int i = 0; i < channels.size(); i++) {
            CableChannel ch = channels.get(i);
            if ((ch.facePortMask & bit) != 0) {
                return ch;
            }
        }
        return null;
    }

    /**
     * Returns the outward-facing OC {@link Node} for exact quadrant port {@code portId}: prefers
     * {@link JackPort#outerNode} if a jack occupies {@code portId}, else the {@link CableChannel}
     * exiting {@code portId}.
     */
    public Node getExternalNodeForPort(int portId) {
        if (portId < 0 || portId >= NetworkConduitGeometry.NUM_PORTS) {
            return null;
        }
        JackPort jp = jacks[portId];
        if (jp != null) {
            return jp.outerNode;
        }
        CableChannel ch = findChannelForPort(portId);
        return (ch != null) ? ch.node : null;
    }

    public boolean hasAnyPortOnFace(ForgeDirection face) {
        if (face == null || face == ForgeDirection.UNKNOWN) {
            return false;
        }
        int base = face.ordinal() << 2;
        for (int q = 0; q < 4; q++) {
            if (jacks[base + q] != null) {
                return true;
            }
        }
        int faceMask = NetworkConduitGeometry.facePortsMask(face);
        for (int i = 0; i < channels.size(); i++) {
            if ((channels.get(i).facePortMask & faceMask) != 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * Resolves the unique exposed node toward a vanilla OpenComputers block on {@code side}:
     * prefers lowest-quadrant {@link JackPort#outerNode} on {@code side}, else lowest-index
     * {@link CableChannel#node} exiting {@code side}. Never exposes more than one lane per face,
     * preventing cross-lane shorting through a single vanilla OC plug.
     */
    public Node getUniqueExposedNodeForVanillaFace(ForgeDirection side) {
        if (side == null || side == ForgeDirection.UNKNOWN) {
            return null;
        }
        int base = side.ordinal() << 2;
        for (int q = 0; q < 4; q++) {
            JackPort jp = jacks[base + q];
            if (jp != null && jp.outerNode != null) {
                return jp.outerNode;
            }
        }
        int faceMask = NetworkConduitGeometry.facePortsMask(side);
        for (int i = 0; i < channels.size(); i++) {
            CableChannel ch = channels.get(i);
            if ((ch.facePortMask & faceMask) != 0 && ch.node != null) {
                return ch.node;
            }
        }
        return null;
    }

    private int getUniqueExposedPortIdForVanillaFace(ForgeDirection side) {
        if (side == null || side == ForgeDirection.UNKNOWN) {
            return -1;
        }
        int base = side.ordinal() << 2;
        for (int q = 0; q < 4; q++) {
            if (jacks[base + q] != null) {
                return base + q;
            }
        }
        for (int i = 0; i < channels.size(); i++) {
            CableChannel ch = channels.get(i);
            for (int q = 0; q < 4; q++) {
                int p = base + q;
                if ((ch.facePortMask & (1 << p)) != 0) {
                    return p;
                }
            }
        }
        return -1;
    }

    // -------------------------------------------------------------------------
    // SidedEnvironment (Anti-Short-Circuit Rule)
    // -------------------------------------------------------------------------

    @Override
    public Node sidedNode(ForgeDirection side) {
        if (side == null || side == ForgeDirection.UNKNOWN) {
            return null;
        }
        TileEntity neighbor = getLoadedNeighborTile(side);
        if (neighbor instanceof TileEntityNetworkConduit) {
            // CRITICAL: block OC's Network.joinOrCreateNetwork() from shorting mismatched lanes!
            return null;
        }
        if (worldObj != null && !worldObj.isRemote) {
            ensureNodesCreated();
        }
        return getUniqueExposedNodeForVanillaFace(side);
    }

    @Override
    @SideOnly(Side.CLIENT)
    public boolean canConnect(ForgeDirection side) {
        if (side == null || side == ForgeDirection.UNKNOWN) {
            return false;
        }
        TileEntity neighbor = getLoadedNeighborTile(side);
        if (neighbor instanceof TileEntityNetworkConduit) {
            return false;
        }
        return hasAnyPortOnFace(side);
    }

    private TileEntity getLoadedNeighborTile(ForgeDirection side) {
        if (worldObj == null || side == null || side == ForgeDirection.UNKNOWN) {
            return null;
        }
        int nx = xCoord + side.offsetX;
        int ny = yCoord + side.offsetY;
        int nz = zCoord + side.offsetZ;
        if (ny < 0 || ny >= 256 || !worldObj.blockExists(nx, ny, nz)) {
            return null;
        }
        return worldObj.getTileEntity(nx, ny, nz);
    }

    /**
     * Checks whether block {@code (x, y, z)} exposes an OpenComputers network connection on
     * {@code sideOnNeighbor}, working consistently on both server and client (where OC client
     * TileEntities may return {@code null} from {@code sidedNode}/{@code node} while still
     * implementing {@link SidedEnvironment#canConnect} / {@link Environment}).
     */
    public static boolean hasVanillaOcConnection(World world, int x, int y, int z, ForgeDirection sideOnNeighbor) {
        if (world == null || sideOnNeighbor == null || sideOnNeighbor == ForgeDirection.UNKNOWN) {
            return false;
        }
        TileEntity te = world.getTileEntity(x, y, z);
        if (te == null || te instanceof TileEntityNetworkConduit) {
            return false;
        }
        if (te instanceof SidedEnvironment) {
            return CommonProxy.canSidedEnvironmentConnectSafe((SidedEnvironment) te, sideOnNeighbor, world.isRemote);
        }
        if (te instanceof Environment) {
            if (!world.isRemote) {
                return ((Environment) te).node() != null;
            }
            return true;
        }
        return false;
    }

    // -------------------------------------------------------------------------
    // Mutations (Placement, Smart Connect, Rings, Merging, Wire Cutter, Dye)
    // -------------------------------------------------------------------------

    private static final class SmartCablePlan {

        static final SmartCablePlan FAILED = new SmartCablePlan(PlacementOutcome.FAILED, -1, -1, 0, 0, 0);

        final PlacementOutcome outcome;
        final int targetChannelIndex;
        final int absorbChannelIndex;
        final int nextFacePortMask;
        final int nextOctantMask;
        final int nextEdgeMask;

        SmartCablePlan(PlacementOutcome outcome, int targetChannelIndex, int absorbChannelIndex, int nextFacePortMask,
            int nextOctantMask, int nextEdgeMask) {
            this.outcome = outcome;
            this.targetChannelIndex = targetChannelIndex;
            this.absorbChannelIndex = absorbChannelIndex;
            this.nextFacePortMask = nextFacePortMask & 0x00FF_FFFF;
            this.nextOctantMask = nextOctantMask & 0xFF;
            this.nextEdgeMask = sanitizeInternalEdges(this.nextOctantMask, nextEdgeMask);
        }
    }

    private int findChannelIndexForOctant(int octant) {
        int bit = NetworkConduitGeometry.octantBit(octant);
        if (bit == 0) {
            return -1;
        }
        for (int i = 0; i < channels.size(); i++) {
            if ((channels.get(i).octantMask & bit) != 0) {
                return i;
            }
        }
        return -1;
    }

    private PlacementOutcome applySmartCablePlan(SmartCablePlan plan, byte color) {
        if (plan == null || plan.outcome == PlacementOutcome.FAILED) {
            return PlacementOutcome.FAILED;
        }
        if (plan.outcome == PlacementOutcome.ADDED_NEW) {
            CableChannel created = new CableChannel(
                plan.nextFacePortMask,
                (byte) plan.nextOctantMask,
                (short) plan.nextEdgeMask,
                color);
            channels.add(created);
            onTopologyMutated();
            return PlacementOutcome.ADDED_NEW;
        }
        CableChannel target = getChannel(plan.targetChannelIndex);
        if (target == null) {
            return PlacementOutcome.FAILED;
        }
        target.facePortMask = plan.nextFacePortMask;
        target.octantMask = (byte) plan.nextOctantMask;
        target.internalEdgeMask = (short) plan.nextEdgeMask;
        if (plan.absorbChannelIndex >= 0 && plan.absorbChannelIndex != plan.targetChannelIndex
            && plan.absorbChannelIndex < channels.size()) {
            CableChannel absorbed = channels.remove(plan.absorbChannelIndex);
            absorbed.disposeNode();
        }
        onTopologyMutated();
        return PlacementOutcome.MODIFIED_EXISTING;
    }

    /**
     * Pure read-only preview for placing via {@link #addOrSmartConnectCable} into a brand-new empty
     * conduit block (zero TileEntity allocation).
     */
    public static List<NetworkConduitGeometry.Box> previewNewConduitAddOrSmartConnectCable(ForgeDirection attachFace,
        int quadrant, ForgeDirection preferredExitDir) {
        if (attachFace == null || attachFace == ForgeDirection.UNKNOWN) {
            return Collections.emptyList();
        }
        int entryPort = NetworkConduitGeometry.portId(attachFace, quadrant);
        int o1 = NetworkConduitGeometry.octantForPort(entryPort);
        int bit1 = NetworkConduitGeometry.octantBit(o1);
        boolean isTurn = (preferredExitDir != null && preferredExitDir != ForgeDirection.UNKNOWN
            && preferredExitDir != attachFace
            && preferredExitDir != attachFace.getOpposite());
        if (!isTurn) {
            int exitPort = NetworkConduitGeometry.oppositePort(entryPort);
            int o2 = NetworkConduitGeometry.octantForPort(exitPort);
            int edgeBit = NetworkConduitGeometry.internalEdgeBit(NetworkConduitGeometry.internalEdgeId(o1, o2));
            return NetworkConduitGeometry.buildCableChannelBoxes(
                NetworkConduitGeometry.portBit(entryPort) | NetworkConduitGeometry.portBit(exitPort),
                bit1 | NetworkConduitGeometry.octantBit(o2),
                edgeBit,
                0);
        }
        int portOnO1 = NetworkConduitGeometry.portForOctantOnFace(o1, preferredExitDir);
        if (portOnO1 >= 0) {
            return NetworkConduitGeometry.buildCableChannelBoxes(
                NetworkConduitGeometry.portBit(entryPort) | NetworkConduitGeometry.portBit(portOnO1),
                bit1,
                0,
                0);
        }
        int oNext = NetworkConduitGeometry.flipOctantAlongAxis(o1, preferredExitDir);
        int exitPort = NetworkConduitGeometry.portForOctantOnFace(oNext, preferredExitDir);
        int edgeBit = NetworkConduitGeometry.internalEdgeBit(NetworkConduitGeometry.internalEdgeId(o1, oNext));
        return NetworkConduitGeometry.buildCableChannelBoxes(
            NetworkConduitGeometry.portBit(entryPort) | NetworkConduitGeometry.portBit(exitPort),
            bit1 | NetworkConduitGeometry.octantBit(oNext),
            edgeBit,
            0);
    }

    /**
     * Pure read-only preview for placing via {@link #addStraightCableAlongAxis} into a brand-new
     * empty conduit block (zero TileEntity allocation).
     */
    public static List<NetworkConduitGeometry.Box> previewNewConduitStraightCableAlongAxis(ForgeDirection axisDir,
        int octant) {
        if (axisDir == null || axisDir == ForgeDirection.UNKNOWN || octant < 0
            || octant >= NetworkConduitGeometry.NUM_OCTANTS) {
            return Collections.emptyList();
        }
        int o1 = octant;
        int o2 = NetworkConduitGeometry.flipOctantAlongAxis(o1, axisDir);
        int p1 = NetworkConduitGeometry
            .portForOctantOnFace(o1, NetworkConduitGeometry.faceAwayFromAdjacentOctant(o1, o2));
        int p2 = NetworkConduitGeometry
            .portForOctantOnFace(o2, NetworkConduitGeometry.faceAwayFromAdjacentOctant(o2, o1));
        if (p1 < 0 || p2 < 0) {
            return Collections.emptyList();
        }
        int edgeBit = NetworkConduitGeometry.internalEdgeBit(NetworkConduitGeometry.internalEdgeId(o1, o2));
        return NetworkConduitGeometry.buildCableChannelBoxes(
            NetworkConduitGeometry.portBit(p1) | NetworkConduitGeometry.portBit(p2),
            NetworkConduitGeometry.octantBit(o1) | NetworkConduitGeometry.octantBit(o2),
            edgeBit,
            0);
    }

    private SmartCablePlan planSmartConnect(ForgeDirection attachFace, int quadrant, ForgeDirection preferredExitDir,
        boolean allowMerge) {
        if (attachFace == null || attachFace == ForgeDirection.UNKNOWN) {
            return SmartCablePlan.FAILED;
        }
        int entryPort = NetworkConduitGeometry.portId(attachFace, quadrant);
        int entryBit = NetworkConduitGeometry.portBit(entryPort);
        int o1 = NetworkConduitGeometry.octantForPort(entryPort);
        int bit1 = NetworkConduitGeometry.octantBit(o1);

        boolean isTurn = (preferredExitDir != null && preferredExitDir != ForgeDirection.UNKNOWN
            && preferredExitDir != attachFace
            && preferredExitDir != attachFace.getOpposite());
        boolean singleOctantBend = false;
        int targetOct;
        int exitPort;
        if (!isTurn) {
            exitPort = NetworkConduitGeometry.oppositePort(entryPort);
            targetOct = NetworkConduitGeometry.octantForPort(exitPort);
        } else {
            int portOnO1 = NetworkConduitGeometry.portForOctantOnFace(o1, preferredExitDir);
            if (portOnO1 >= 0) {
                singleOctantBend = true;
                targetOct = o1;
                exitPort = portOnO1;
            } else {
                targetOct = NetworkConduitGeometry.flipOctantAlongAxis(o1, preferredExitDir);
                exitPort = NetworkConduitGeometry.portForOctantOnFace(targetOct, preferredExitDir);
            }
        }
        if (exitPort < 0) {
            return SmartCablePlan.FAILED;
        }
        int exitBit = NetworkConduitGeometry.portBit(exitPort);
        int bitTarget = NetworkConduitGeometry.octantBit(targetOct);
        int bridgeBit = singleOctantBend ? 0
            : NetworkConduitGeometry.internalEdgeBit(NetworkConduitGeometry.internalEdgeId(o1, targetOct));

        int idxA = findChannelIndexForOctant(o1);
        int idxB = singleOctantBend ? idxA : findChannelIndexForOctant(targetOct);

        if (!allowMerge) {
            if (idxA >= 0 || channels.size() >= NetworkConduitGeometry.MAX_CABLE_CHANNELS) {
                return SmartCablePlan.FAILED;
            }
            if (singleOctantBend) {
                return new SmartCablePlan(PlacementOutcome.ADDED_NEW, -1, -1, entryBit | exitBit, bit1, 0);
            }
            if (idxB < 0) {
                return new SmartCablePlan(
                    PlacementOutcome.ADDED_NEW,
                    -1,
                    -1,
                    entryBit | exitBit,
                    bit1 | bitTarget,
                    bridgeBit);
            }
            return new SmartCablePlan(PlacementOutcome.ADDED_NEW, -1, -1, entryBit, bit1, 0);
        }

        // allowMerge == true
        if (idxA < 0) {
            if (singleOctantBend) {
                if (channels.size() >= NetworkConduitGeometry.MAX_CABLE_CHANNELS) {
                    return SmartCablePlan.FAILED;
                }
                return new SmartCablePlan(PlacementOutcome.ADDED_NEW, -1, -1, entryBit | exitBit, bit1, 0);
            }
            if (idxB < 0) {
                if (channels.size() >= NetworkConduitGeometry.MAX_CABLE_CHANNELS) {
                    return SmartCablePlan.FAILED;
                }
                return new SmartCablePlan(
                    PlacementOutcome.ADDED_NEW,
                    -1,
                    -1,
                    entryBit | exitBit,
                    bit1 | bitTarget,
                    bridgeBit);
            }
            // o1 is FREE and targetOct is owned by chB -> bridge o1 + entryPort directly into chB!
            CableChannel chB = channels.get(idxB);
            int nFace = chB.facePortMask | entryBit;
            int nOct = (chB.octantMask & 0xFF) | bit1;
            int nEdge = (chB.internalEdgeMask & NetworkConduitGeometry.ALL_INTERNAL_EDGES_MASK) | bridgeBit;
            return new SmartCablePlan(PlacementOutcome.MODIFIED_EXISTING, idxB, -1, nFace, nOct, nEdge);
        }

        // o1 is already owned by chA.
        CableChannel chA = channels.get(idxA);
        int oldFace = chA.facePortMask & 0x00FF_FFFF;
        int oldOct = chA.octantMask & 0xFF;
        int oldEdge = chA.internalEdgeMask & NetworkConduitGeometry.ALL_INTERNAL_EDGES_MASK;
        boolean hadEntry = (oldFace & entryBit) != 0;

        if (!isTurn) {
            if (hadEntry) {
                return SmartCablePlan.FAILED;
            }
            int nFace = oldFace | entryBit;
            int nOct = oldOct;
            int nEdge = oldEdge;
            int trimPort = findUnusedStraightTailPort(nFace, nOct, nEdge, o1);
            if (trimPort >= 0) {
                int otherOct = NetworkConduitGeometry.octantForPort(trimPort);
                nFace &= ~NetworkConduitGeometry.portBit(trimPort);
                nOct &= ~NetworkConduitGeometry.octantBit(otherOct);
                nEdge = sanitizeInternalEdges(nOct, nEdge);
            }
            return new SmartCablePlan(PlacementOutcome.MODIFIED_EXISTING, idxA, -1, nFace, nOct, nEdge);
        }

        if (singleOctantBend) {
            int addPorts = entryBit | exitBit;
            if ((oldFace & addPorts) == addPorts) {
                return SmartCablePlan.FAILED;
            }
            int nFace = oldFace | addPorts;
            int nOct = oldOct;
            int nEdge = oldEdge;
            if (!hadEntry && Integer.bitCount(oldOct) == 2 && Integer.bitCount(oldEdge) == 1
                && Integer.bitCount(oldFace) == 2) {
                int trimPort = findUnusedTailPortOnOtherOctant(oldFace, oldOct, o1);
                if (trimPort >= 0) {
                    int otherOct = NetworkConduitGeometry.octantForPort(trimPort);
                    nFace &= ~NetworkConduitGeometry.portBit(trimPort);
                    nOct &= ~NetworkConduitGeometry.octantBit(otherOct);
                    nEdge = sanitizeInternalEdges(nOct, nEdge);
                }
            }
            return new SmartCablePlan(PlacementOutcome.MODIFIED_EXISTING, idxA, -1, nFace, nOct, nEdge);
        }

        // Perpendicular turn into adjacent targetOct.
        if (idxB < 0) {
            int nFace = oldFace | entryBit | exitBit;
            int nOct = oldOct | bitTarget;
            int nEdge = oldEdge | bridgeBit;
            return new SmartCablePlan(PlacementOutcome.MODIFIED_EXISTING, idxA, -1, nFace, nOct, nEdge);
        }
        if (idxB == idxA) {
            int nFace = oldFace | entryBit;
            int nEdge = oldEdge | bridgeBit;
            if (nFace == oldFace && nEdge == oldEdge) {
                return SmartCablePlan.FAILED;
            }
            return new SmartCablePlan(PlacementOutcome.MODIFIED_EXISTING, idxA, -1, nFace, oldOct, nEdge);
        }
        CableChannel chB = channels.get(idxB);
        int nFace = oldFace | chB.facePortMask | entryBit;
        int nOct = oldOct | (chB.octantMask & 0xFF);
        int nEdge = oldEdge | (chB.internalEdgeMask & NetworkConduitGeometry.ALL_INTERNAL_EDGES_MASK) | bridgeBit;
        return new SmartCablePlan(PlacementOutcome.MODIFIED_EXISTING, idxA, idxB, nFace, nOct, nEdge);
    }

    /** Checks whether {@link #addOrSmartConnectCable} will succeed without mutating state. */
    public boolean canAddOrSmartConnectCable(ForgeDirection attachFace, int quadrant, ForgeDirection preferredExitDir,
        boolean allowMerge) {
        return planSmartConnect(attachFace, quadrant, preferredExitDir, allowMerge).outcome != PlacementOutcome.FAILED;
    }

    /** Computes exact preview boxes for {@link #addOrSmartConnectCable} without mutating state. */
    public List<NetworkConduitGeometry.Box> previewAddOrSmartConnectCable(ForgeDirection attachFace, int quadrant,
        ForgeDirection preferredExitDir, boolean allowMerge) {
        SmartCablePlan plan = planSmartConnect(attachFace, quadrant, preferredExitDir, allowMerge);
        if (plan.outcome == PlacementOutcome.FAILED) {
            return Collections.emptyList();
        }
        return NetworkConduitGeometry
            .buildCableChannelBoxes(plan.nextFacePortMask, plan.nextOctantMask, plan.nextEdgeMask, getJackPortMask());
    }

    /**
     * Places a directional or crosshair-turning cable entering {@code (attachFace, quadrant)} and
     * exiting toward {@code preferredExitDir} (or straight opposite when {@code null}/collinear).
     * When {@code allowMerge} is {@code true}, approaching an occupied target octant bridges and
     * merges directly instead of spawning a dead disconnected stub; when {@code false}, keeps
     * parallel lanes strictly isolated.
     */
    public PlacementOutcome addOrSmartConnectCable(ForgeDirection attachFace, int quadrant,
        ForgeDirection preferredExitDir, byte color, boolean allowMerge) {
        SmartCablePlan plan = planSmartConnect(attachFace, quadrant, preferredExitDir, allowMerge);
        return applySmartCablePlan(plan, color);
    }

    private SmartCablePlan planStraightAlongAxis(ForgeDirection axisDir, int octant, boolean allowMerge) {
        if (axisDir == null || axisDir == ForgeDirection.UNKNOWN || octant < 0
            || octant >= NetworkConduitGeometry.NUM_OCTANTS) {
            return SmartCablePlan.FAILED;
        }
        int o1 = octant;
        int o2 = NetworkConduitGeometry.flipOctantAlongAxis(o1, axisDir);
        int p1 = NetworkConduitGeometry
            .portForOctantOnFace(o1, NetworkConduitGeometry.faceAwayFromAdjacentOctant(o1, o2));
        int p2 = NetworkConduitGeometry
            .portForOctantOnFace(o2, NetworkConduitGeometry.faceAwayFromAdjacentOctant(o2, o1));
        if (p1 < 0 || p2 < 0) {
            return SmartCablePlan.FAILED;
        }
        int p1Bit = NetworkConduitGeometry.portBit(p1);
        int p2Bit = NetworkConduitGeometry.portBit(p2);
        int bit1 = NetworkConduitGeometry.octantBit(o1);
        int bit2 = NetworkConduitGeometry.octantBit(o2);
        int bridgeBit = NetworkConduitGeometry.internalEdgeBit(NetworkConduitGeometry.internalEdgeId(o1, o2));

        int idx1 = findChannelIndexForOctant(o1);
        int idx2 = findChannelIndexForOctant(o2);

        if (idx1 < 0 && idx2 < 0) {
            if (channels.size() >= NetworkConduitGeometry.MAX_CABLE_CHANNELS) {
                return SmartCablePlan.FAILED;
            }
            return new SmartCablePlan(PlacementOutcome.ADDED_NEW, -1, -1, p1Bit | p2Bit, bit1 | bit2, bridgeBit);
        }

        if (!allowMerge) {
            if (idx1 < 0 && channels.size() < NetworkConduitGeometry.MAX_CABLE_CHANNELS) {
                return new SmartCablePlan(PlacementOutcome.ADDED_NEW, -1, -1, p1Bit, bit1, 0);
            }
            return SmartCablePlan.FAILED;
        }

        if (idx1 >= 0 && idx2 < 0) {
            CableChannel ch1 = channels.get(idx1);
            int nFace = ch1.facePortMask | p2Bit;
            int nOct = (ch1.octantMask & 0xFF) | bit2;
            int nEdge = (ch1.internalEdgeMask & NetworkConduitGeometry.ALL_INTERNAL_EDGES_MASK) | bridgeBit;
            return new SmartCablePlan(PlacementOutcome.MODIFIED_EXISTING, idx1, -1, nFace, nOct, nEdge);
        }
        if (idx1 < 0 && idx2 >= 0) {
            CableChannel ch2 = channels.get(idx2);
            int nFace = ch2.facePortMask | p1Bit;
            int nOct = (ch2.octantMask & 0xFF) | bit1;
            int nEdge = (ch2.internalEdgeMask & NetworkConduitGeometry.ALL_INTERNAL_EDGES_MASK) | bridgeBit;
            return new SmartCablePlan(PlacementOutcome.MODIFIED_EXISTING, idx2, -1, nFace, nOct, nEdge);
        }
        if (idx1 == idx2) {
            CableChannel ch = channels.get(idx1);
            int oldFace = ch.facePortMask & 0x00FF_FFFF;
            int oldEdge = ch.internalEdgeMask & NetworkConduitGeometry.ALL_INTERNAL_EDGES_MASK;
            if ((oldEdge & bridgeBit) == 0) {
                return new SmartCablePlan(
                    PlacementOutcome.MODIFIED_EXISTING,
                    idx1,
                    -1,
                    oldFace,
                    ch.octantMask & 0xFF,
                    oldEdge | bridgeBit);
            }
            int nFace = oldFace | p1Bit | p2Bit;
            if (nFace != oldFace) {
                return new SmartCablePlan(
                    PlacementOutcome.MODIFIED_EXISTING,
                    idx1,
                    -1,
                    nFace,
                    ch.octantMask & 0xFF,
                    oldEdge);
            }
            return SmartCablePlan.FAILED;
        }
        // Two distinct channels at o1 and o2 -> bridge and merge!
        CableChannel ch1 = channels.get(idx1);
        CableChannel ch2 = channels.get(idx2);
        int nFace = ch1.facePortMask | ch2.facePortMask;
        int nOct = (ch1.octantMask & 0xFF) | (ch2.octantMask & 0xFF);
        int nEdge = (ch1.internalEdgeMask & NetworkConduitGeometry.ALL_INTERNAL_EDGES_MASK)
            | (ch2.internalEdgeMask & NetworkConduitGeometry.ALL_INTERNAL_EDGES_MASK)
            | bridgeBit;
        return new SmartCablePlan(PlacementOutcome.MODIFIED_EXISTING, idx1, idx2, nFace, nOct, nEdge);
    }

    /** Checks whether {@link #addStraightCableAlongAxis} will succeed without mutating state. */
    public boolean canAddStraightCableAlongAxis(ForgeDirection axisDir, int octant, boolean allowMerge) {
        return planStraightAlongAxis(axisDir, octant, allowMerge).outcome != PlacementOutcome.FAILED;
    }

    /** Computes exact preview boxes for {@link #addStraightCableAlongAxis} without mutating state. */
    public List<NetworkConduitGeometry.Box> previewAddStraightCableAlongAxis(ForgeDirection axisDir, int octant,
        boolean allowMerge) {
        SmartCablePlan plan = planStraightAlongAxis(axisDir, octant, allowMerge);
        if (plan.outcome == PlacementOutcome.FAILED) {
            return Collections.emptyList();
        }
        return NetworkConduitGeometry
            .buildCableChannelBoxes(plan.nextFacePortMask, plan.nextOctantMask, plan.nextEdgeMask, getJackPortMask());
    }

    /**
     * Places a straight 2-octant cable running flat along {@code axisDir} through {@code octant}
     * and {@code flipOctantAlongAxis(octant, axisDir)} (used when placing along a plain floor/wall).
     */
    public PlacementOutcome addStraightCableAlongAxis(ForgeDirection axisDir, int octant, byte color,
        boolean allowMerge) {
        SmartCablePlan plan = planStraightAlongAxis(axisDir, octant, allowMerge);
        return applySmartCablePlan(plan, color);
    }

    private static final class SmartTurnPlan {

        static final SmartTurnPlan INVALID = new SmartTurnPlan(
            false,
            -1,
            -1,
            0,
            0,
            0,
            Collections.<NetworkConduitGeometry.Box>emptyList());

        final boolean valid;
        final int targetChannelIndex;
        final int absorbChannelIndex;
        final int nextFacePortMask;
        final int nextOctantMask;
        final int nextEdgeMask;
        final List<NetworkConduitGeometry.Box> previewBoxes;

        SmartTurnPlan(boolean valid, int targetChannelIndex, int absorbChannelIndex, int nextFacePortMask,
            int nextOctantMask, int nextEdgeMask, List<NetworkConduitGeometry.Box> previewBoxes) {
            this.valid = valid;
            this.targetChannelIndex = targetChannelIndex;
            this.absorbChannelIndex = absorbChannelIndex;
            this.nextFacePortMask = nextFacePortMask & 0x00FF_FFFF;
            this.nextOctantMask = nextOctantMask & 0xFF;
            this.nextEdgeMask = sanitizeInternalEdges(this.nextOctantMask, nextEdgeMask);
            this.previewBoxes = previewBoxes;
        }
    }

    private SmartTurnPlan planSmartTurn(int channelIndex, int hitOctant, ForgeDirection clickedSide,
        boolean allowMerge) {
        CableChannel ch = getChannel(channelIndex);
        if (ch == null || clickedSide == null || clickedSide == ForgeDirection.UNKNOWN) {
            return SmartTurnPlan.INVALID;
        }
        int octMask = ch.octantMask & 0xFF;
        int faceMask = ch.facePortMask & 0x00FF_FFFF;
        int edgeMask = ch.internalEdgeMask & NetworkConduitGeometry.ALL_INTERNAL_EDGES_MASK;
        int oct = hitOctant;
        if (oct < 0 || (octMask & NetworkConduitGeometry.octantBit(oct)) == 0) {
            oct = findBestOctantForFace(ch, clickedSide);
        }
        if (oct < 0) {
            return SmartTurnPlan.INVALID;
        }
        int jackMask = getJackPortMask();
        int port = NetworkConduitGeometry.portForOctantOnFace(oct, clickedSide);
        if (port >= 0) {
            int portBit = NetworkConduitGeometry.portBit(port);
            if ((faceMask & portBit) != 0) {
                return SmartTurnPlan.INVALID;
            }
            List<NetworkConduitGeometry.Box> preview = Collections
                .singletonList(NetworkConduitGeometry.cableArmBox(port, (jackMask & portBit) != 0));
            return new SmartTurnPlan(true, channelIndex, -1, faceMask | portBit, octMask, edgeMask, preview);
        }

        // clickedSide points across the block interior from oct toward nextOct.
        int nextOct = NetworkConduitGeometry.flipOctantAlongAxis(oct, clickedSide);
        int edgeId = NetworkConduitGeometry.internalEdgeId(oct, nextOct);
        int edgeBit = NetworkConduitGeometry.internalEdgeBit(edgeId);
        int nextIdx = findChannelIndexForOctant(nextOct);
        if (nextIdx == channelIndex) {
            if ((edgeMask & edgeBit) == 0) {
                // Close a ring inside the same block!
                List<NetworkConduitGeometry.Box> preview = Collections
                    .singletonList(NetworkConduitGeometry.octantBridgeBox(edgeId));
                return new SmartTurnPlan(true, channelIndex, -1, faceMask, octMask, edgeMask | edgeBit, preview);
            }
            int farPort = NetworkConduitGeometry.portForOctantOnFace(nextOct, clickedSide);
            if (farPort >= 0) {
                int farBit = NetworkConduitGeometry.portBit(farPort);
                if ((faceMask & farBit) == 0) {
                    List<NetworkConduitGeometry.Box> preview = Collections
                        .singletonList(NetworkConduitGeometry.cableArmBox(farPort, (jackMask & farBit) != 0));
                    return new SmartTurnPlan(true, channelIndex, -1, faceMask | farBit, octMask, edgeMask, preview);
                }
            }
            return SmartTurnPlan.INVALID;
        }
        if (nextIdx >= 0) {
            if (!allowMerge) {
                return SmartTurnPlan.INVALID;
            }
            CableChannel other = channels.get(nextIdx);
            int nFace = faceMask | other.facePortMask;
            int nOct = octMask | (other.octantMask & 0xFF);
            int nEdge = edgeMask | (other.internalEdgeMask & NetworkConduitGeometry.ALL_INTERNAL_EDGES_MASK) | edgeBit;
            List<NetworkConduitGeometry.Box> preview = Collections
                .singletonList(NetworkConduitGeometry.octantBridgeBox(edgeId));
            return new SmartTurnPlan(true, channelIndex, nextIdx, nFace, nOct, nEdge, preview);
        }

        // nextOct is FREE -> extend ch into nextOct + edge + face arm toward clickedSide.
        int farPort = NetworkConduitGeometry.portForOctantOnFace(nextOct, clickedSide);
        int farBit = (farPort >= 0) ? NetworkConduitGeometry.portBit(farPort) : 0;
        List<NetworkConduitGeometry.Box> preview = new ArrayList<NetworkConduitGeometry.Box>(3);
        preview.add(NetworkConduitGeometry.octantBridgeBox(edgeId));
        preview.add(NetworkConduitGeometry.octantHubBox(nextOct));
        if (farPort >= 0) {
            preview.add(NetworkConduitGeometry.cableArmBox(farPort, (jackMask & farBit) != 0));
        }
        return new SmartTurnPlan(
            true,
            channelIndex,
            -1,
            faceMask | farBit,
            octMask | NetworkConduitGeometry.octantBit(nextOct),
            edgeMask | edgeBit,
            preview);
    }

    /** Checks whether {@link #smartTurnOrExtendCableInBlock} would succeed without mutating state. */
    public boolean canSmartTurnOrExtendCableInBlock(int channelIndex, int hitOctant, ForgeDirection clickedSide,
        boolean allowMerge) {
        return planSmartTurn(channelIndex, hitOctant, clickedSide, allowMerge).valid;
    }

    /** Computes exact preview boxes for {@link #smartTurnOrExtendCableInBlock} without mutating state. */
    public List<NetworkConduitGeometry.Box> previewSmartTurnOrExtendCableInBlock(int channelIndex, int hitOctant,
        ForgeDirection clickedSide, boolean allowMerge) {
        return planSmartTurn(channelIndex, hitOctant, clickedSide, allowMerge).previewBoxes;
    }

    /**
     * Turns, extends, merges, or closes a 1-block ring on {@code channelIndex} toward
     * {@code clickedSide} directly inside this block (used when clicking a cable's perpendicular
     * side face with {@link ItemNetworkCable} without holding Shift).
     */
    public boolean smartTurnOrExtendCableInBlock(int channelIndex, int hitOctant, ForgeDirection clickedSide,
        boolean allowMerge) {
        SmartTurnPlan plan = planSmartTurn(channelIndex, hitOctant, clickedSide, allowMerge);
        if (!plan.valid) {
            return false;
        }
        CableChannel ch = getChannel(plan.targetChannelIndex);
        if (ch == null) {
            return false;
        }
        ch.facePortMask = plan.nextFacePortMask;
        ch.octantMask = (byte) plan.nextOctantMask;
        ch.internalEdgeMask = (short) plan.nextEdgeMask;
        if (plan.absorbChannelIndex >= 0 && plan.absorbChannelIndex != plan.targetChannelIndex
            && plan.absorbChannelIndex < channels.size()) {
            CableChannel absorbed = channels.remove(plan.absorbChannelIndex);
            absorbed.disposeNode();
        }
        onTopologyMutated();
        return true;
    }

    private int[] findShortestChannelPath(int chIndexA, int chIndexB, int preferredStartOct) {
        if (chIndexA == chIndexB) {
            return null;
        }
        CableChannel chA = getChannel(chIndexA);
        CableChannel chB = getChannel(chIndexB);
        if (chA == null || chB == null) {
            return null;
        }
        int octsA = chA.octantMask & 0xFF;
        int octsB = chB.octantMask & 0xFF;
        if (octsA == 0 || octsB == 0) {
            return null;
        }
        int blocked = getOccupiedOctantMask() & ~octsA & ~octsB;
        int[] bestPath = null;
        boolean bestStartsPreferred = false;
        for (int oA = 0; oA < NetworkConduitGeometry.NUM_OCTANTS; oA++) {
            if ((octsA & (1 << oA)) == 0) {
                continue;
            }
            for (int oB = 0; oB < NetworkConduitGeometry.NUM_OCTANTS; oB++) {
                if ((octsB & (1 << oB)) == 0) {
                    continue;
                }
                int[] path = NetworkConduitGeometry.findShortestFreeOctantPath(oA, oB, blocked);
                if (path == null || path.length < 2) {
                    continue;
                }
                boolean startsPref = (oA == preferredStartOct);
                if (bestPath == null || path.length < bestPath.length
                    || (path.length == bestPath.length && startsPref && !bestStartsPreferred)) {
                    bestPath = path;
                    bestStartsPreferred = startsPref;
                }
            }
        }
        return bestPath;
    }

    private static List<NetworkConduitGeometry.Box> buildPathPreviewBoxes(int[] path) {
        if (path == null || path.length < 2) {
            return Collections.emptyList();
        }
        List<NetworkConduitGeometry.Box> boxes = new ArrayList<NetworkConduitGeometry.Box>(path.length * 2 - 3);
        for (int i = 0; i + 1 < path.length; i++) {
            int e = NetworkConduitGeometry.internalEdgeId(path[i], path[i + 1]);
            if (e >= 0) {
                boxes.add(NetworkConduitGeometry.octantBridgeBox(e));
            }
            if (i + 1 < path.length - 1) {
                boxes.add(NetworkConduitGeometry.octantHubBox(path[i + 1]));
            }
        }
        return boxes;
    }

    /** Computes exact preview boxes for {@link #connectChannelsInSameBlock} without mutating state. */
    public List<NetworkConduitGeometry.Box> previewConnectChannelsInSameBlock(int chIndexA, int chIndexB,
        int preferredStartOct) {
        return buildPathPreviewBoxes(findShortestChannelPath(chIndexA, chIndexB, preferredStartOct));
    }

    /**
     * Connects any two {@link CableChannel}s inside this block — even on non-adjacent faces or
     * diagonally opposite octants (e.g. {@code o=0} to {@code o=7}) — via shortest free-octant BFS,
     * merging {@code chIndexB} into {@code chIndexA} with a single unified OC {@link Node}.
     */
    public boolean connectChannelsInSameBlock(int chIndexA, int chIndexB, int preferredStartOct) {
        int[] path = findShortestChannelPath(chIndexA, chIndexB, preferredStartOct);
        if (path == null || path.length < 2) {
            return false;
        }
        CableChannel chA = channels.get(chIndexA);
        CableChannel chB = channels.get(chIndexB);
        int pathOcts = 0;
        int pathEdges = 0;
        for (int i = 0; i < path.length; i++) {
            pathOcts |= NetworkConduitGeometry.octantBit(path[i]);
            if (i + 1 < path.length) {
                pathEdges |= NetworkConduitGeometry
                    .internalEdgeBit(NetworkConduitGeometry.internalEdgeId(path[i], path[i + 1]));
            }
        }
        int mergedOcts = ((chA.octantMask & 0xFF) | (chB.octantMask & 0xFF) | pathOcts) & 0xFF;
        int mergedPorts = (chA.facePortMask | chB.facePortMask) & 0x00FF_FFFF;
        int mergedEdges = sanitizeInternalEdges(
            mergedOcts,
            (chA.internalEdgeMask & NetworkConduitGeometry.ALL_INTERNAL_EDGES_MASK)
                | (chB.internalEdgeMask & NetworkConduitGeometry.ALL_INTERNAL_EDGES_MASK)
                | pathEdges);
        chA.octantMask = (byte) mergedOcts;
        chA.facePortMask = mergedPorts;
        chA.internalEdgeMask = (short) mergedEdges;
        channels.remove(chIndexB);
        chB.disposeNode();
        onTopologyMutated();
        return true;
    }

    /** Read-only preview for Wire Cutter right-click at {@code (channelIndex, hitOctant, hitEdgeId, clickedSide)}. */
    public WireCutterPreview previewWireCutterToggleAtHit(int channelIndex, int hitOctant, int hitEdgeId,
        ForgeDirection clickedSide) {
        CableChannel ch = getChannel(channelIndex);
        if (ch == null) {
            return WireCutterPreview.EMPTY;
        }
        int octMask = ch.octantMask & 0xFF;
        int faceMask = ch.facePortMask & 0x00FF_FFFF;
        int edgeMask = ch.internalEdgeMask & NetworkConduitGeometry.ALL_INTERNAL_EDGES_MASK;
        int jackMask = getJackPortMask();

        if (hitEdgeId >= 0) {
            int edgeBit = NetworkConduitGeometry.internalEdgeBit(hitEdgeId);
            if (edgeBit == 0 || (edgeMask & edgeBit) == 0) {
                return WireCutterPreview.EMPTY;
            }
            List<Integer> comps = findConnectedComponents(octMask, edgeMask & ~edgeBit);
            if (comps.size() > 1 && channels.size() + (comps.size() - 1) > NetworkConduitGeometry.MAX_CABLE_CHANNELS) {
                return WireCutterPreview.EMPTY;
            }
            return new WireCutterPreview(
                WireCutterActionKind.CUT,
                Collections.singletonList(NetworkConduitGeometry.octantBridgeBox(hitEdgeId)));
        }

        if (hitOctant < 0 || (octMask & NetworkConduitGeometry.octantBit(hitOctant)) == 0 || clickedSide == null
            || clickedSide == ForgeDirection.UNKNOWN) {
            return WireCutterPreview.EMPTY;
        }
        int port = NetworkConduitGeometry.portForOctantOnFace(hitOctant, clickedSide);
        if (port >= 0) {
            int portBit = NetworkConduitGeometry.portBit(port);
            boolean hasJack = (jackMask & portBit) != 0;
            WireCutterActionKind kind = ((faceMask & portBit) != 0) ? WireCutterActionKind.CUT
                : WireCutterActionKind.CONNECT;
            return new WireCutterPreview(
                kind,
                Collections.singletonList(NetworkConduitGeometry.cableArmBox(port, hasJack)));
        }

        int nextOct = NetworkConduitGeometry.flipOctantAlongAxis(hitOctant, clickedSide);
        int edgeId = NetworkConduitGeometry.internalEdgeId(hitOctant, nextOct);
        int edgeBit = NetworkConduitGeometry.internalEdgeBit(edgeId);
        int nextIdx = findChannelIndexForOctant(nextOct);
        if (nextIdx == channelIndex) {
            if ((edgeMask & edgeBit) != 0) {
                List<Integer> comps = findConnectedComponents(octMask, edgeMask & ~edgeBit);
                if (comps.size() > 1
                    && channels.size() + (comps.size() - 1) > NetworkConduitGeometry.MAX_CABLE_CHANNELS) {
                    return WireCutterPreview.EMPTY;
                }
                return new WireCutterPreview(
                    WireCutterActionKind.CUT,
                    Collections.singletonList(NetworkConduitGeometry.octantBridgeBox(edgeId)));
            }
            return new WireCutterPreview(
                WireCutterActionKind.CONNECT,
                Collections.singletonList(NetworkConduitGeometry.octantBridgeBox(edgeId)));
        }
        if (nextIdx >= 0) {
            return new WireCutterPreview(
                WireCutterActionKind.CONNECT,
                Collections.singletonList(NetworkConduitGeometry.octantBridgeBox(edgeId)));
        }
        int farPort = NetworkConduitGeometry.portForOctantOnFace(nextOct, clickedSide);
        List<NetworkConduitGeometry.Box> boxes = new ArrayList<NetworkConduitGeometry.Box>(3);
        boxes.add(NetworkConduitGeometry.octantBridgeBox(edgeId));
        boxes.add(NetworkConduitGeometry.octantHubBox(nextOct));
        if (farPort >= 0) {
            boxes.add(
                NetworkConduitGeometry
                    .cableArmBox(farPort, (jackMask & NetworkConduitGeometry.portBit(farPort)) != 0));
        }
        return new WireCutterPreview(WireCutterActionKind.CONNECT, boxes);
    }

    /**
     * Precise Wire Cutter right-click action: cuts an internal bridge (opening a ring or splitting
     * into 2 independent channels with separate OC {@link Node}s), toggles a face port ON/OFF,
     * toggles/closes an internal bridge, merges an adjacent sibling channel, or extends into a free
     * adjacent octant.
     */
    public WireCutterActionKind wireCutterToggleAtHit(int channelIndex, int hitOctant, int hitEdgeId,
        ForgeDirection clickedSide) {
        CableChannel ch = getChannel(channelIndex);
        if (ch == null) {
            return WireCutterActionKind.NONE;
        }
        int octMask = ch.octantMask & 0xFF;
        int faceMask = ch.facePortMask & 0x00FF_FFFF;
        int edgeMask = ch.internalEdgeMask & NetworkConduitGeometry.ALL_INTERNAL_EDGES_MASK;

        if (hitEdgeId >= 0) {
            return cutInternalEdge(channelIndex, hitEdgeId);
        }

        if (hitOctant < 0 || (octMask & NetworkConduitGeometry.octantBit(hitOctant)) == 0 || clickedSide == null
            || clickedSide == ForgeDirection.UNKNOWN) {
            return WireCutterActionKind.NONE;
        }

        int port = NetworkConduitGeometry.portForOctantOnFace(hitOctant, clickedSide);
        if (port >= 0) {
            int portBit = NetworkConduitGeometry.portBit(port);
            if ((faceMask & portBit) != 0) {
                int nextFace = faceMask & ~portBit;
                int nextOct = octMask;
                int nextEdge = edgeMask;
                if (Integer.bitCount(nextOct) > 1 && !octantHasAnyPort(nextFace, hitOctant)) {
                    int deg = octantEdgeDegree(nextOct, nextEdge, hitOctant);
                    if (deg == 0 || (deg == 1 && nextFace != 0)) {
                        nextOct &= ~NetworkConduitGeometry.octantBit(hitOctant);
                        nextEdge = sanitizeInternalEdges(nextOct, nextEdge);
                    }
                }
                ch.facePortMask = nextFace;
                ch.octantMask = (byte) nextOct;
                ch.internalEdgeMask = (short) nextEdge;
                onTopologyMutated();
                return WireCutterActionKind.CUT;
            }
            ch.facePortMask = faceMask | portBit;
            onTopologyMutated();
            return WireCutterActionKind.CONNECT;
        }

        int nextOct = NetworkConduitGeometry.flipOctantAlongAxis(hitOctant, clickedSide);
        int edgeId = NetworkConduitGeometry.internalEdgeId(hitOctant, nextOct);
        int edgeBit = NetworkConduitGeometry.internalEdgeBit(edgeId);
        int nextIdx = findChannelIndexForOctant(nextOct);
        if (nextIdx == channelIndex) {
            if ((edgeMask & edgeBit) != 0) {
                return cutInternalEdge(channelIndex, edgeId);
            }
            ch.internalEdgeMask = (short) (edgeMask | edgeBit);
            onTopologyMutated();
            return WireCutterActionKind.CONNECT;
        }
        if (nextIdx >= 0) {
            CableChannel other = channels.get(nextIdx);
            int mergedOcts = octMask | (other.octantMask & 0xFF);
            ch.octantMask = (byte) mergedOcts;
            ch.facePortMask = (faceMask | other.facePortMask) & 0x00FF_FFFF;
            ch.internalEdgeMask = (short) sanitizeInternalEdges(
                mergedOcts,
                edgeMask | (other.internalEdgeMask & NetworkConduitGeometry.ALL_INTERNAL_EDGES_MASK) | edgeBit);
            channels.remove(nextIdx);
            other.disposeNode();
            onTopologyMutated();
            return WireCutterActionKind.CONNECT;
        }

        // nextOct is FREE -> extend ch into nextOct + edge + face arm toward clickedSide.
        int farPort = NetworkConduitGeometry.portForOctantOnFace(nextOct, clickedSide);
        ch.octantMask = (byte) (octMask | NetworkConduitGeometry.octantBit(nextOct));
        ch.internalEdgeMask = (short) (edgeMask | edgeBit);
        if (farPort >= 0) {
            ch.facePortMask = faceMask | NetworkConduitGeometry.portBit(farPort);
        }
        onTopologyMutated();
        return WireCutterActionKind.CONNECT;
    }

    private WireCutterActionKind cutInternalEdge(int channelIndex, int edgeId) {
        CableChannel ch = getChannel(channelIndex);
        int edgeBit = NetworkConduitGeometry.internalEdgeBit(edgeId);
        if (ch == null || edgeBit == 0) {
            return WireCutterActionKind.NONE;
        }
        int octMask = ch.octantMask & 0xFF;
        int edgeMask = ch.internalEdgeMask & NetworkConduitGeometry.ALL_INTERNAL_EDGES_MASK;
        if ((edgeMask & edgeBit) == 0) {
            return WireCutterActionKind.NONE;
        }
        int nextEdgeMask = edgeMask & ~edgeBit;
        List<Integer> comps = findConnectedComponents(octMask, nextEdgeMask);
        if (comps.size() <= 1) {
            // Still 1 connected component (e.g. opening a closed 4-octant ring into a U-shape!).
            ch.internalEdgeMask = (short) nextEdgeMask;
            onTopologyMutated();
            return WireCutterActionKind.CUT;
        }
        if (channels.size() + (comps.size() - 1) > NetworkConduitGeometry.MAX_CABLE_CHANNELS) {
            return WireCutterActionKind.NONE;
        }
        int origPorts = ch.facePortMask & 0x00FF_FFFF;
        byte origColor = ch.color;

        int comp0Octs = comps.get(0)
            .intValue();
        ch.octantMask = (byte) comp0Octs;
        ch.facePortMask = filterPortsForOctants(origPorts, comp0Octs);
        ch.internalEdgeMask = (short) sanitizeInternalEdges(comp0Octs, nextEdgeMask);

        for (int c = 1; c < comps.size(); c++) {
            int compOcts = comps.get(c)
                .intValue();
            int compPorts = filterPortsForOctants(origPorts, compOcts);
            int compEdges = sanitizeInternalEdges(compOcts, nextEdgeMask);
            channels.add(new CableChannel(compPorts, (byte) compOcts, (short) compEdges, origColor));
        }
        onTopologyMutated();
        return WireCutterActionKind.CUT;
    }

    private int findNearestReachableSiblingIndex(int channelIndex, int hitOctant, ForgeDirection lookDir) {
        CableChannel ch = getChannel(channelIndex);
        if (ch == null || channels.size() < 2) {
            return -1;
        }
        int bestIdx = -1;
        int bestLen = Integer.MAX_VALUE;
        int bestLookScore = Integer.MIN_VALUE;
        boolean bestStartsHit = false;
        for (int otherIdx = 0; otherIdx < channels.size(); otherIdx++) {
            if (otherIdx == channelIndex) {
                continue;
            }
            int[] path = findShortestChannelPath(channelIndex, otherIdx, hitOctant);
            if (path == null || path.length < 2) {
                continue;
            }
            int lookScore = 0;
            if (lookDir != null && lookDir != ForgeDirection.UNKNOWN) {
                int startOct = path[0];
                int endOct = path[path.length - 1];
                int dx = (endOct & 1) - (startOct & 1);
                int dy = ((endOct >>> 1) & 1) - ((startOct >>> 1) & 1);
                int dz = ((endOct >>> 2) & 1) - ((startOct >>> 2) & 1);
                lookScore = dx * lookDir.offsetX + dy * lookDir.offsetY + dz * lookDir.offsetZ;
                if (NetworkConduitGeometry.flipOctantAlongAxis(startOct, lookDir) == path[1]) {
                    lookScore += 2;
                }
            }
            boolean startsHit = (path[0] == hitOctant);
            if (bestIdx < 0 || path.length < bestLen
                || (path.length == bestLen && lookScore > bestLookScore)
                || (path.length == bestLen && lookScore == bestLookScore && startsHit && !bestStartsHit)) {
                bestIdx = otherIdx;
                bestLen = path.length;
                bestLookScore = lookScore;
                bestStartsHit = startsHit;
            }
        }
        return bestIdx;
    }

    private int findMissingInternalEdgeInChannel(CableChannel ch, int preferredOctant, ForgeDirection lookDir) {
        if (ch == null) {
            return -1;
        }
        int octMask = ch.octantMask & 0xFF;
        int edgeMask = ch.internalEdgeMask & NetworkConduitGeometry.ALL_INTERNAL_EDGES_MASK;
        int bestEdge = -1;
        int bestScore = Integer.MIN_VALUE;
        for (int e = 0; e < NetworkConduitGeometry.NUM_INTERNAL_EDGES; e++) {
            if ((edgeMask & (1 << e)) != 0) {
                continue;
            }
            int a = NetworkConduitGeometry.internalEdgeOctantA(e);
            int b = NetworkConduitGeometry.internalEdgeOctantB(e);
            if ((octMask & (1 << a)) == 0 || (octMask & (1 << b)) == 0) {
                continue;
            }
            int score = 0;
            if (a == preferredOctant || b == preferredOctant) {
                score += 4;
                if (lookDir != null && lookDir != ForgeDirection.UNKNOWN
                    && NetworkConduitGeometry.flipOctantAlongAxis(preferredOctant, lookDir) == ((a == preferredOctant)
                        ? b
                        : a)) {
                    score += 4;
                }
            }
            if (bestEdge < 0 || score > bestScore) {
                bestEdge = e;
                bestScore = score;
            }
        }
        return bestEdge;
    }

    /** Read-only preview for Wire Cutter Shift+Right-Click at {@code (channelIndex, hitOctant, lookDir)}. */
    public WireCutterPreview previewWireCutterShiftAction(int channelIndex, int hitOctant, ForgeDirection lookDir) {
        CableChannel ch = getChannel(channelIndex);
        if (ch == null) {
            return WireCutterPreview.EMPTY;
        }
        int octMask = ch.octantMask & 0xFF;
        int oct = hitOctant;
        if (oct < 0 || (octMask & NetworkConduitGeometry.octantBit(oct)) == 0) {
            oct = (octMask != 0) ? Integer.numberOfTrailingZeros(octMask) : -1;
        }
        if (oct < 0) {
            return WireCutterPreview.EMPTY;
        }
        if (channels.size() >= 2) {
            int siblingIdx = findNearestReachableSiblingIndex(channelIndex, oct, lookDir);
            if (siblingIdx >= 0) {
                List<NetworkConduitGeometry.Box> pathBoxes = previewConnectChannelsInSameBlock(
                    channelIndex,
                    siblingIdx,
                    oct);
                if (!pathBoxes.isEmpty()) {
                    return new WireCutterPreview(WireCutterActionKind.CONNECT, pathBoxes);
                }
            }
        }
        int missingEdge = findMissingInternalEdgeInChannel(ch, oct, lookDir);
        if (missingEdge >= 0) {
            return new WireCutterPreview(
                WireCutterActionKind.CONNECT,
                Collections.singletonList(NetworkConduitGeometry.octantBridgeBox(missingEdge)));
        }
        if (lookDir != null && lookDir != ForgeDirection.UNKNOWN) {
            return previewWireCutterToggleAtHit(channelIndex, oct, -1, lookDir);
        }
        return WireCutterPreview.EMPTY;
    }

    /**
     * Wire Cutter Shift+Right-Click action: bridges &amp; merges the nearest reachable sibling
     * channel in the same block (even diagonally opposite octants via BFS), or closes an open ring
     * on a single channel, or toggles the connection along {@code lookDir}.
     */
    public WireCutterActionKind wireCutterShiftAction(int channelIndex, int hitOctant, ForgeDirection lookDir) {
        CableChannel ch = getChannel(channelIndex);
        if (ch == null) {
            return WireCutterActionKind.NONE;
        }
        int octMask = ch.octantMask & 0xFF;
        int oct = hitOctant;
        if (oct < 0 || (octMask & NetworkConduitGeometry.octantBit(oct)) == 0) {
            oct = (octMask != 0) ? Integer.numberOfTrailingZeros(octMask) : -1;
        }
        if (oct < 0) {
            return WireCutterActionKind.NONE;
        }
        if (channels.size() >= 2) {
            int siblingIdx = findNearestReachableSiblingIndex(channelIndex, oct, lookDir);
            if (siblingIdx >= 0 && connectChannelsInSameBlock(channelIndex, siblingIdx, oct)) {
                return WireCutterActionKind.CONNECT;
            }
        }
        int missingEdge = findMissingInternalEdgeInChannel(ch, oct, lookDir);
        if (missingEdge >= 0) {
            ch.internalEdgeMask = (short) ((ch.internalEdgeMask & NetworkConduitGeometry.ALL_INTERNAL_EDGES_MASK)
                | NetworkConduitGeometry.internalEdgeBit(missingEdge));
            onTopologyMutated();
            return WireCutterActionKind.CONNECT;
        }
        if (lookDir != null && lookDir != ForgeDirection.UNKNOWN) {
            return wireCutterToggleAtHit(channelIndex, oct, -1, lookDir);
        }
        return WireCutterActionKind.NONE;
    }

    /**
     * Checks whether {@link #addOrBendCable(ForgeDirection, int, byte)} will succeed without
     * mutating state (shared by client feasibility checks and highlight preview).
     */
    public boolean canAddOrBendCable(ForgeDirection attachFace, int quadrant) {
        if (attachFace == null || attachFace == ForgeDirection.UNKNOWN) {
            return false;
        }
        int entryPort = NetworkConduitGeometry.portId(attachFace, quadrant);
        int exitPort = NetworkConduitGeometry.oppositePort(entryPort);
        int o1 = NetworkConduitGeometry.octantForPort(entryPort);
        int o2 = NetworkConduitGeometry.octantForPort(exitPort);
        int occupied = getOccupiedOctantMask();
        int bit1 = NetworkConduitGeometry.octantBit(o1);
        int bit2 = NetworkConduitGeometry.octantBit(o2);

        if ((occupied & (bit1 | bit2)) == 0) {
            return channels.size() < NetworkConduitGeometry.MAX_CABLE_CHANNELS;
        }
        CableChannel existing = findChannelForOctant(o1);
        if (existing != null) {
            return (existing.facePortMask & NetworkConduitGeometry.portBit(entryPort)) == 0;
        }
        if ((occupied & bit1) == 0) {
            return channels.size() < NetworkConduitGeometry.MAX_CABLE_CHANNELS;
        }
        return false;
    }

    /**
     * Computes the exact preview boxes that {@link #addOrBendCable(ForgeDirection, int, byte)}
     * would create or bend into, or an empty list if placement would fail.
     */
    public List<NetworkConduitGeometry.Box> previewAddOrBendCable(ForgeDirection attachFace, int quadrant) {
        if (attachFace == null || attachFace == ForgeDirection.UNKNOWN) {
            return Collections.emptyList();
        }
        int entryPort = NetworkConduitGeometry.portId(attachFace, quadrant);
        int exitPort = NetworkConduitGeometry.oppositePort(entryPort);
        int o1 = NetworkConduitGeometry.octantForPort(entryPort);
        int o2 = NetworkConduitGeometry.octantForPort(exitPort);
        int occupied = getOccupiedOctantMask();
        int bit1 = NetworkConduitGeometry.octantBit(o1);
        int bit2 = NetworkConduitGeometry.octantBit(o2);
        int jackMask = getJackPortMask();

        if ((occupied & (bit1 | bit2)) == 0) {
            if (channels.size() >= NetworkConduitGeometry.MAX_CABLE_CHANNELS) {
                return Collections.emptyList();
            }
            int mask = NetworkConduitGeometry.portBit(entryPort) | NetworkConduitGeometry.portBit(exitPort);
            int edgeBit = NetworkConduitGeometry.internalEdgeBit(NetworkConduitGeometry.internalEdgeId(o1, o2));
            return NetworkConduitGeometry.buildCableChannelBoxes(mask, bit1 | bit2, edgeBit, jackMask);
        }

        CableChannel existing = findChannelForOctant(o1);
        if (existing != null) {
            int entryBit = NetworkConduitGeometry.portBit(entryPort);
            if ((existing.facePortMask & entryBit) != 0) {
                return Collections.emptyList();
            }
            int simFaceMask = existing.facePortMask | entryBit;
            int simOctMask = existing.octantMask & 0xFF;
            int simEdgeMask = existing.internalEdgeMask & NetworkConduitGeometry.ALL_INTERNAL_EDGES_MASK;
            int trimPort = findUnusedStraightTailPort(simFaceMask, simOctMask, simEdgeMask, o1);
            if (trimPort >= 0) {
                int otherOct = NetworkConduitGeometry.octantForPort(trimPort);
                simFaceMask &= ~NetworkConduitGeometry.portBit(trimPort);
                simOctMask &= ~NetworkConduitGeometry.octantBit(otherOct);
                simEdgeMask = sanitizeInternalEdges(simOctMask, simEdgeMask);
            }
            return NetworkConduitGeometry.buildCableChannelBoxes(simFaceMask, simOctMask, simEdgeMask, jackMask);
        }

        if ((occupied & bit1) == 0 && channels.size() < NetworkConduitGeometry.MAX_CABLE_CHANNELS) {
            return NetworkConduitGeometry
                .buildCableChannelBoxes(NetworkConduitGeometry.portBit(entryPort), bit1, 0, jackMask);
        }
        return Collections.emptyList();
    }

    /**
     * Checks whether a Jack exists at {@code jackPortId}, is not yet plugged into any cable, and
     * {@link #plugCableIntoJack(int, byte)} will succeed.
     */
    public boolean canPlugCableIntoJack(int jackPortId) {
        if (jackPortId < 0 || jackPortId >= jacks.length || jacks[jackPortId] == null) {
            return false;
        }
        if (findChannelForPort(jackPortId) != null) {
            return false;
        }
        return canAddOrBendCable(
            NetworkConduitGeometry.faceOfPort(jackPortId),
            NetworkConduitGeometry.quadrantOfPort(jackPortId));
    }

    /**
     * Computes the exact preview boxes for plugging a cable into {@code jackPortId} inside this
     * block, or an empty list if already plugged or blocked.
     */
    public List<NetworkConduitGeometry.Box> previewPlugCableIntoJack(int jackPortId) {
        if (!canPlugCableIntoJack(jackPortId)) {
            return Collections.emptyList();
        }
        return previewAddOrBendCable(
            NetworkConduitGeometry.faceOfPort(jackPortId),
            NetworkConduitGeometry.quadrantOfPort(jackPortId));
    }

    /** Checks whether {@link #addJack(ForgeDirection, int)} will succeed on {@code (face, quadrant)}. */
    public boolean canAddJack(ForgeDirection face, int quadrant) {
        if (face == null || face == ForgeDirection.UNKNOWN) {
            return false;
        }
        int portId = NetworkConduitGeometry.portId(face, quadrant);
        return jacks[portId] == null;
    }

    /**
     * Inserts a new straight cable channel along {@code (attachFace, q) <-> (attachFace.opposite, q)}
     * when both octants are free, or bends an existing channel 90 degrees ({@code L-bend}) if
     * {@code attachFace} enters an already-occupied octant perpendicularly, or places a 1-octant
     * stub if only the entry octant is free.
     */
    public PlacementOutcome addOrBendCable(ForgeDirection attachFace, int quadrant, byte color) {
        if (attachFace == null || attachFace == ForgeDirection.UNKNOWN) {
            return PlacementOutcome.FAILED;
        }
        int entryPort = NetworkConduitGeometry.portId(attachFace, quadrant);
        int exitPort = NetworkConduitGeometry.oppositePort(entryPort);
        int o1 = NetworkConduitGeometry.octantForPort(entryPort);
        int o2 = NetworkConduitGeometry.octantForPort(exitPort);
        int occupied = getOccupiedOctantMask();
        int bit1 = NetworkConduitGeometry.octantBit(o1);
        int bit2 = NetworkConduitGeometry.octantBit(o2);

        // Case 1: both octants free -> new independent straight cable channel!
        if ((occupied & (bit1 | bit2)) == 0) {
            if (channels.size() >= NetworkConduitGeometry.MAX_CABLE_CHANNELS) {
                return PlacementOutcome.FAILED;
            }
            int mask = NetworkConduitGeometry.portBit(entryPort) | NetworkConduitGeometry.portBit(exitPort);
            CableChannel ch = new CableChannel(mask, (byte) (bit1 | bit2), color);
            channels.add(ch);
            onTopologyMutated();
            return PlacementOutcome.ADDED_NEW;
        }

        // Case 2: entry octant already occupied -> 90-degree L-bend if entryPort is perpendicular!
        CableChannel existing = findChannelForOctant(o1);
        if (existing != null) {
            int entryBit = NetworkConduitGeometry.portBit(entryPort);
            if ((existing.facePortMask & entryBit) != 0) {
                return PlacementOutcome.FAILED;
            }
            existing.facePortMask |= entryBit;
            // If this channel was a straight 2-octant run whose far port on the other octant is
            // unlinked (no jack, no neighbor connection), trim that far octant to produce a crisp
            // 1-octant L-bend freeing the unused octant for parallel cables.
            tryTrimUnusedStraightTailAfterBend(existing, o1);
            onTopologyMutated();
            return PlacementOutcome.MODIFIED_EXISTING;
        }

        // Case 3: entry octant free, far octant blocked by a perpendicular cable -> 1-octant stub.
        if ((occupied & bit1) == 0 && channels.size() < NetworkConduitGeometry.MAX_CABLE_CHANNELS) {
            CableChannel stub = new CableChannel(NetworkConduitGeometry.portBit(entryPort), (byte) bit1, color);
            channels.add(stub);
            onTopologyMutated();
            return PlacementOutcome.ADDED_NEW;
        }

        return PlacementOutcome.FAILED;
    }

    private void tryTrimUnusedStraightTailAfterBend(CableChannel ch, int bentOctant) {
        int trimPort = findUnusedStraightTailPort(
            ch.facePortMask,
            ch.octantMask & 0xFF,
            ch.internalEdgeMask & NetworkConduitGeometry.ALL_INTERNAL_EDGES_MASK,
            bentOctant);
        if (trimPort < 0) {
            return;
        }
        int otherOct = NetworkConduitGeometry.octantForPort(trimPort);
        ch.facePortMask &= ~NetworkConduitGeometry.portBit(trimPort);
        ch.octantMask = (byte) ((ch.octantMask & 0xFF) & ~NetworkConduitGeometry.octantBit(otherOct));
        ch.internalEdgeMask = (short) sanitizeInternalEdges(ch.octantMask & 0xFF, ch.internalEdgeMask);
    }

    private int findUnusedStraightTailPort(int facePortMask, int octMask, int edgeMask, int bentOctant) {
        if (Integer.bitCount(octMask) != 2 || Integer.bitCount(edgeMask) != 1 || Integer.bitCount(facePortMask) != 3) {
            return -1;
        }
        return findUnusedTailPortOnOtherOctant(facePortMask, octMask, bentOctant);
    }

    private int findUnusedTailPortOnOtherOctant(int facePortMask, int octMask, int bentOctant) {
        int otherOct = Integer.numberOfTrailingZeros(octMask & ~NetworkConduitGeometry.octantBit(bentOctant));
        // Find ports in ch belonging to otherOct.
        int otherPorts = 0;
        int otherPortId = -1;
        for (int p = 0; p < NetworkConduitGeometry.NUM_PORTS; p++) {
            if ((facePortMask & (1 << p)) != 0 && NetworkConduitGeometry.octantForPort(p) == otherOct) {
                otherPorts++;
                otherPortId = p;
            }
        }
        if (otherPorts != 1 || otherPortId < 0) {
            return -1;
        }
        // Only trim if the far port is NOT plugged into a local jack and NOT connected to a neighbor.
        if (jacks[otherPortId] != null) {
            return -1;
        }
        if (hasNeighborConnectionAtPort(otherPortId)) {
            return -1;
        }
        return otherPortId;
    }

    private boolean hasNeighborConnectionAtPort(int portId) {
        if (worldObj != null && worldObj.isRemote
            && (externalConnectedPortMask & NetworkConduitGeometry.portBit(portId)) != 0) {
            return true;
        }
        ForgeDirection face = NetworkConduitGeometry.faceOfPort(portId);
        TileEntity neighbor = getLoadedNeighborTile(face);
        if (neighbor == null) {
            return false;
        }
        if (neighbor instanceof TileEntityNetworkConduit) {
            TileEntityNetworkConduit other = (TileEntityNetworkConduit) neighbor;
            int opp = NetworkConduitGeometry.oppositePort(portId);
            return other.getJack(opp) != null || other.findChannelForPort(opp) != null;
        }
        if (neighbor instanceof SidedEnvironment) {
            return ((SidedEnvironment) neighbor).sidedNode(face.getOpposite()) != null;
        }
        if (neighbor instanceof Environment) {
            return ((Environment) neighbor).node() != null;
        }
        return false;
    }

    /**
     * Plugs a cable directly into an existing {@link JackPort} inside this same conduit block
     * (connecting {@code jack.innerNode} to the cable channel's node with zero air gap).
     */
    public PlacementOutcome plugCableIntoJack(int jackPortId, byte color) {
        if (jackPortId < 0 || jackPortId >= jacks.length || jacks[jackPortId] == null) {
            return PlacementOutcome.FAILED;
        }
        return addOrBendCable(
            NetworkConduitGeometry.faceOfPort(jackPortId),
            NetworkConduitGeometry.quadrantOfPort(jackPortId),
            color);
    }

    /** Checks whether {@link #toggleCableArm(int, ForgeDirection, int)} would succeed. */
    public boolean canToggleCableArm(int channelIndex, ForgeDirection face, int preferredOctant) {
        return computeToggledCableState(channelIndex, face, preferredOctant) >= 0L;
    }

    /**
     * Computes the exact resulting boxes of {@link #toggleCableArm(int, ForgeDirection, int)}
     * without mutating state, or an empty list if toggling would fail.
     */
    public List<NetworkConduitGeometry.Box> previewToggleCableArm(int channelIndex, ForgeDirection face,
        int preferredOctant) {
        long nextState = computeToggledCableState(channelIndex, face, preferredOctant);
        if (nextState < 0L) {
            return Collections.emptyList();
        }
        int nextFaceMask = (int) (nextState & 0x00FF_FFFFL);
        int nextOctMask = (int) ((nextState >>> 24) & 0xFFL);
        int nextEdgeMask = (int) ((nextState >>> 32) & 0x0FFFL);
        return NetworkConduitGeometry
            .buildCableChannelBoxes(nextFaceMask, nextOctMask, nextEdgeMask, getJackPortMask());
    }

    /**
     * Toggles a cable arm on {@code face} for {@code channelIndex} (used by Shift+Right-Click with
     * bare hand to disconnect/reconnect arms).
     */
    public boolean toggleCableArm(int channelIndex, ForgeDirection face, int preferredOctant) {
        long nextState = computeToggledCableState(channelIndex, face, preferredOctant);
        if (nextState < 0L) {
            return false;
        }
        CableChannel ch = getChannel(channelIndex);
        ch.facePortMask = (int) (nextState & 0x00FF_FFFFL);
        ch.octantMask = (byte) ((nextState >>> 24) & 0xFFL);
        ch.internalEdgeMask = (short) ((nextState >>> 32) & 0x0FFFL);
        onTopologyMutated();
        return true;
    }

    private long computeToggledCableState(int channelIndex, ForgeDirection face, int preferredOctant) {
        CableChannel ch = getChannel(channelIndex);
        if (ch == null || face == null || face == ForgeDirection.UNKNOWN) {
            return -1L;
        }
        int octMask = ch.octantMask & 0xFF;
        int faceMask = ch.facePortMask & 0x00FF_FFFF;
        int edgeMask = ch.internalEdgeMask & NetworkConduitGeometry.ALL_INTERNAL_EDGES_MASK;
        int oct = preferredOctant;
        if (oct < 0 || (octMask & NetworkConduitGeometry.octantBit(oct)) == 0) {
            oct = findBestOctantForFace(ch, face);
        }
        if (oct < 0) {
            return -1L;
        }
        int port = NetworkConduitGeometry.portForOctantOnFace(oct, face);
        if (port < 0) {
            // The aimed octant is on the far half of face's axis; check if stepping into the
            // adjacent octant toward face is either already owned by ch or currently free.
            int nextOct = NetworkConduitGeometry.flipOctantAlongAxis(oct, face);
            int nextBit = NetworkConduitGeometry.octantBit(nextOct);
            int otherOccupied = getOccupiedOctantMask() & ~octMask;
            if ((otherOccupied & nextBit) != 0) {
                return -1L;
            }
            octMask |= nextBit;
            edgeMask |= NetworkConduitGeometry.internalEdgeBit(NetworkConduitGeometry.internalEdgeId(oct, nextOct));
            port = NetworkConduitGeometry.portForOctantOnFace(nextOct, face);
            if (port < 0) {
                return -1L;
            }
            faceMask |= NetworkConduitGeometry.portBit(port);
        } else {
            int portBit = NetworkConduitGeometry.portBit(port);
            if ((faceMask & portBit) != 0) {
                faceMask &= ~portBit;
                octMask = prunePortlessLeafOctants(faceMask, octMask, edgeMask);
                edgeMask = sanitizeInternalEdges(octMask, edgeMask);
            } else {
                faceMask |= portBit;
            }
        }
        return (((long) (edgeMask & 0x0FFF)) << 32) | (((long) (octMask & 0xFF)) << 24) | (faceMask & 0x00FF_FFFFL);
    }

    private static int sanitizeInternalEdges(int octantMask, int edgeMask) {
        int effOcts = octantMask & 0xFF;
        int effEdges = edgeMask & NetworkConduitGeometry.ALL_INTERNAL_EDGES_MASK;
        int valid = 0;
        for (int e = 0; e < NetworkConduitGeometry.NUM_INTERNAL_EDGES; e++) {
            int bit = 1 << e;
            if ((effEdges & bit) != 0) {
                int a = NetworkConduitGeometry.internalEdgeOctantA(e);
                int b = NetworkConduitGeometry.internalEdgeOctantB(e);
                if ((effOcts & (1 << a)) != 0 && (effOcts & (1 << b)) != 0) {
                    valid |= bit;
                }
            }
        }
        return valid;
    }

    private static int octantEdgeDegree(int octMask, int edgeMask, int octant) {
        int deg = 0;
        for (int bit = 1; bit <= 4; bit <<= 1) {
            int nb = octant ^ bit;
            if ((octMask & (1 << nb)) != 0) {
                int e = NetworkConduitGeometry.internalEdgeId(octant, nb);
                if (e >= 0 && (edgeMask & (1 << e)) != 0) {
                    deg++;
                }
            }
        }
        return deg;
    }

    private static List<Integer> findConnectedComponents(int octantMask, int internalEdgeMask) {
        List<Integer> components = new ArrayList<Integer>(2);
        int remaining = octantMask & 0xFF;
        int effEdges = sanitizeInternalEdges(remaining, internalEdgeMask);
        int[] queue = new int[NetworkConduitGeometry.NUM_OCTANTS];
        while (remaining != 0) {
            int seed = Integer.numberOfTrailingZeros(remaining);
            int comp = 1 << seed;
            remaining &= ~comp;
            int head = 0;
            int tail = 0;
            queue[tail++] = seed;
            while (head < tail) {
                int cur = queue[head++];
                for (int bit = 1; bit <= 4; bit <<= 1) {
                    int nb = cur ^ bit;
                    int nbBit = 1 << nb;
                    if ((remaining & nbBit) == 0) {
                        continue;
                    }
                    int e = NetworkConduitGeometry.internalEdgeId(cur, nb);
                    if (e >= 0 && (effEdges & (1 << e)) != 0) {
                        comp |= nbBit;
                        remaining &= ~nbBit;
                        queue[tail++] = nb;
                    }
                }
            }
            components.add(Integer.valueOf(comp));
        }
        return components;
    }

    private static int filterPortsForOctants(int facePortMask, int octantMask) {
        int result = 0;
        for (int p = 0; p < NetworkConduitGeometry.NUM_PORTS; p++) {
            int bit = 1 << p;
            if ((facePortMask & bit) != 0) {
                int o = NetworkConduitGeometry.octantForPort(p);
                if ((octantMask & (1 << o)) != 0) {
                    result |= bit;
                }
            }
        }
        return result;
    }

    private static int prunePortlessLeafOctants(int faceMask, int octMask, int edgeMask) {
        int cur = octMask & 0xFF;
        int curEdges = sanitizeInternalEdges(cur, edgeMask);
        boolean changed = true;
        while (changed && Integer.bitCount(cur) > 1) {
            changed = false;
            for (int o = 0; o < NetworkConduitGeometry.NUM_OCTANTS; o++) {
                int bit = 1 << o;
                if ((cur & bit) == 0 || octantHasAnyPort(faceMask, o)) {
                    continue;
                }
                if (octantEdgeDegree(cur, curEdges, o) <= 1) {
                    cur &= ~bit;
                    curEdges = sanitizeInternalEdges(cur, curEdges);
                    changed = true;
                    if (Integer.bitCount(cur) <= 1) {
                        break;
                    }
                }
            }
        }
        return cur;
    }

    private static boolean octantHasAnyPort(int faceMask, int octant) {
        for (int f = 0; f < ForgeDirection.VALID_DIRECTIONS.length; f++) {
            int p = NetworkConduitGeometry.portForOctantOnFace(octant, ForgeDirection.VALID_DIRECTIONS[f]);
            if (p >= 0 && (faceMask & (1 << p)) != 0) {
                return true;
            }
        }
        return false;
    }

    private static int findBestOctantForFace(CableChannel ch, ForgeDirection face) {
        int octMask = ch.octantMask & 0xFF;
        // Prefer an owned octant that directly touches face.
        for (int o = 0; o < NetworkConduitGeometry.NUM_OCTANTS; o++) {
            if ((octMask & (1 << o)) != 0 && NetworkConduitGeometry.portForOctantOnFace(o, face) >= 0) {
                return o;
            }
        }
        // Fallback: first owned octant.
        return (octMask != 0) ? Integer.numberOfTrailingZeros(octMask) : -1;
    }

    /** Mounts a new {@link JackPort} flush on {@code (face, quadrant)} inside this block. */
    public boolean addJack(ForgeDirection face, int quadrant) {
        if (face == null || face == ForgeDirection.UNKNOWN) {
            return false;
        }
        int portId = NetworkConduitGeometry.portId(face, quadrant);
        if (jacks[portId] != null) {
            return false;
        }
        jacks[portId] = new JackPort((byte) portId);
        onTopologyMutated();
        return true;
    }

    /** Removes the {@link JackPort} at {@code portId} (leaving all other parts intact). */
    public boolean removeJack(int portId) {
        if (portId < 0 || portId >= jacks.length || jacks[portId] == null) {
            return false;
        }
        jacks[portId].disposeNodes();
        jacks[portId] = null;
        onTopologyMutated();
        return true;
    }

    /** Removes the {@link CableChannel} at {@code channelIndex} (leaving all other parts intact). */
    public boolean removeCableChannel(int channelIndex) {
        if (channelIndex < 0 || channelIndex >= channels.size()) {
            return false;
        }
        CableChannel removed = channels.remove(channelIndex);
        removed.disposeNode();
        onTopologyMutated();
        return true;
    }

    /** Recolors ONLY the specified {@link CableChannel}. */
    public boolean setCableColor(int channelIndex, byte color) {
        CableChannel ch = getChannel(channelIndex);
        if (ch == null) {
            return false;
        }
        byte clamped = (byte) (color & 15);
        if (ch.color == clamped) {
            return false;
        }
        ch.color = clamped;
        markDirty();
        if (worldObj != null && !worldObj.isRemote) {
            worldObj.markBlockForUpdate(xCoord, yCoord, zCoord);
        }
        return true;
    }

    private void onTopologyMutated() {
        markDirty();
        if (worldObj == null || !worldObj.isRemote) {
            ensureNodesCreated();
            syncConnections();
            if (worldObj != null) {
                worldObj.markBlockForUpdate(xCoord, yCoord, zCoord);
                notifyAdjacentConduits();
            }
        }
    }

    private void notifyAdjacentConduits() {
        for (int i = 0; i < ForgeDirection.VALID_DIRECTIONS.length; i++) {
            TileEntity neighbor = getLoadedNeighborTile(ForgeDirection.VALID_DIRECTIONS[i]);
            if (neighbor instanceof TileEntityNetworkConduit) {
                ((TileEntityNetworkConduit) neighbor).syncConnections();
            }
        }
    }

    // -------------------------------------------------------------------------
    // Explicit Graph Wiring (1:1 Quadrant Matching + Vanilla OC Interop)
    // -------------------------------------------------------------------------

    /**
     * Synchronizes all internal Jack-to-Cable links, exact quadrant-to-quadrant inter-conduit links,
     * and unique-lane vanilla OpenComputers neighbor links.
     */
    public void syncConnections() {
        if (syncingConnections || (worldObj != null && worldObj.isRemote)) {
            return;
        }
        syncingConnections = true;
        try {
            ensureNodesCreated();

            Map<Node, Set<Node>> desired = new IdentityHashMap<Node, Set<Node>>();
            for (int i = 0; i < channels.size(); i++) {
                Node n = channels.get(i).node;
                if (n != null) {
                    desired.put(n, newIdentitySet());
                }
            }
            for (int p = 0; p < jacks.length; p++) {
                JackPort jp = jacks[p];
                if (jp != null) {
                    if (jp.outerNode != null) {
                        desired.put(jp.outerNode, newIdentitySet());
                    }
                    if (jp.innerNode != null) {
                        desired.put(jp.innerNode, newIdentitySet());
                    }
                }
            }

            // 1. Internal Jack.innerNode <-> CableChannel.node on matching portId (same block).
            for (int p = 0; p < jacks.length; p++) {
                JackPort jp = jacks[p];
                if (jp == null || jp.innerNode == null) {
                    continue;
                }
                CableChannel ch = findChannelForPort(p);
                if (ch != null && ch.node != null) {
                    addDesiredEdge(desired, jp.innerNode, ch.node);
                    addDesiredEdge(desired, ch.node, jp.innerNode);
                }
            }

            // 2. External neighbor faces.
            int newExtMask = 0;
            for (int f = 0; f < ForgeDirection.VALID_DIRECTIONS.length; f++) {
                ForgeDirection face = ForgeDirection.VALID_DIRECTIONS[f];
                TileEntity neighbor = getLoadedNeighborTile(face);
                if (neighbor == null) {
                    continue;
                }
                if (neighbor instanceof TileEntityNetworkConduit) {
                    TileEntityNetworkConduit other = (TileEntityNetworkConduit) neighbor;
                    other.ensureNodesCreated();
                    for (int q = 0; q < 4; q++) {
                        int myPort = NetworkConduitGeometry.portId(face, q);
                        int otherPort = NetworkConduitGeometry.oppositePort(myPort);
                        Node myNode = getExternalNodeForPort(myPort);
                        Node otherNode = other.getExternalNodeForPort(otherPort);
                        if (myNode != null && otherNode != null) {
                            addDesiredEdge(desired, myNode, otherNode);
                        }
                    }
                } else {
                    Node neighborNode = resolveVanillaNeighborNode(neighbor, face.getOpposite());
                    if (neighborNode != null) {
                        Node myExposed = getUniqueExposedNodeForVanillaFace(face);
                        int exposedPort = getUniqueExposedPortIdForVanillaFace(face);
                        if (myExposed != null) {
                            addDesiredEdge(desired, myExposed, neighborNode);
                        }
                        if (exposedPort >= 0) {
                            newExtMask |= NetworkConduitGeometry.portBit(exposedPort);
                        }
                    }
                }
            }

            // 3. Apply connection diff to every owned node.
            for (Map.Entry<Node, Set<Node>> entry : desired.entrySet()) {
                Node owned = entry.getKey();
                Set<Node> targets = entry.getValue();
                // Disconnect stale edges.
                List<Node> toDisconnect = null;
                Iterable<Node> curNeighbors = owned.neighbors();
                if (curNeighbors != null) {
                    for (Node cur : curNeighbors) {
                        if (cur != null && !targets.contains(cur) && (worldObj != null || desired.containsKey(cur))) {
                            if (toDisconnect == null) {
                                toDisconnect = new ArrayList<Node>(2);
                            }
                            toDisconnect.add(cur);
                        }
                    }
                }
                if (toDisconnect != null) {
                    for (int i = 0; i < toDisconnect.size(); i++) {
                        owned.disconnect(toDisconnect.get(i));
                    }
                }
                // Connect missing edges.
                for (Node target : targets) {
                    if (!owned.isNeighborOf(target)) {
                        owned.connect(target);
                    }
                }
            }

            // 4. Update Jack LED states & external boot-collar mask (mark client sync ONLY on change).
            boolean visualChanged = (newExtMask != externalConnectedPortMask);
            externalConnectedPortMask = newExtMask;
            for (int p = 0; p < jacks.length; p++) {
                JackPort jp = jacks[p];
                if (jp != null) {
                    boolean nowLinked = jp.computeLinkedState();
                    if (nowLinked != jp.linked) {
                        jp.linked = nowLinked;
                        visualChanged = true;
                    }
                }
            }
            if (visualChanged) {
                markDirty();
                if (worldObj != null) {
                    worldObj.markBlockForUpdate(xCoord, yCoord, zCoord);
                }
            }
        } finally {
            syncingConnections = false;
        }
    }

    /**
     * Explicit direct connection helper for headless unit tests without a full Minecraft
     * {@code World} (connects exact matching {@code (face, q) <-> (face.opposite, q)} ports between
     * two conduits, verifying zero cross-lane shorting).
     */
    public void syncDirectConduitNeighborForTest(ForgeDirection face, TileEntityNetworkConduit other) {
        if (face == null || face == ForgeDirection.UNKNOWN || other == null) {
            return;
        }
        ensureNodesCreated();
        other.ensureNodesCreated();
        // Wire internal Jack <-> Cable links on both conduits first.
        wireInternalJacksForTest();
        other.wireInternalJacksForTest();
        for (int q = 0; q < 4; q++) {
            int myPort = NetworkConduitGeometry.portId(face, q);
            int otherPort = NetworkConduitGeometry.oppositePort(myPort);
            Node myNode = getExternalNodeForPort(myPort);
            Node otherNode = other.getExternalNodeForPort(otherPort);
            if (myNode != null && otherNode != null && !myNode.isNeighborOf(otherNode)) {
                myNode.connect(otherNode);
            }
        }
        refreshAllJackLinksForTest();
        other.refreshAllJackLinksForTest();
    }

    /** Wires internal Jack.innerNode <-> CableChannel.node and refreshes link state (for tests). */
    public void wireInternalJacksForTest() {
        ensureNodesCreated();
        for (int p = 0; p < jacks.length; p++) {
            JackPort jp = jacks[p];
            if (jp == null || jp.innerNode == null) {
                continue;
            }
            CableChannel ch = findChannelForPort(p);
            if (ch != null && ch.node != null && !jp.innerNode.isNeighborOf(ch.node)) {
                jp.innerNode.connect(ch.node);
            }
        }
        refreshAllJackLinksForTest();
    }

    private void refreshAllJackLinksForTest() {
        for (int p = 0; p < jacks.length; p++) {
            if (jacks[p] != null) {
                jacks[p].linked = jacks[p].computeLinkedState();
            }
        }
    }

    private static Node resolveVanillaNeighborNode(TileEntity neighbor, ForgeDirection sideOnNeighbor) {
        if (neighbor instanceof SidedEnvironment) {
            return ((SidedEnvironment) neighbor).sidedNode(sideOnNeighbor);
        }
        if (neighbor instanceof Environment) {
            return ((Environment) neighbor).node();
        }
        return null;
    }

    private static boolean hasAnyNeighbor(Node node) {
        if (node == null || node.network() == null) {
            return false;
        }
        Iterable<Node> neighbors = node.neighbors();
        return neighbors != null && neighbors.iterator()
            .hasNext();
    }

    private static Set<Node> newIdentitySet() {
        return Collections.newSetFromMap(new IdentityHashMap<Node, Boolean>());
    }

    private static void addDesiredEdge(Map<Node, Set<Node>> desired, Node from, Node to) {
        Set<Node> set = desired.get(from);
        if (set != null && to != null && to != from) {
            set.add(to);
        }
    }

    // -------------------------------------------------------------------------
    // Geometry & Per-Sub-Part Raytracing
    // -------------------------------------------------------------------------

    private List<NetworkConduitGeometry.Box> cachedCollisionBoxes;
    private NetworkConduitGeometry.Box cachedUnionBox;
    private long cachedGeometryHash;
    private boolean geometryCacheValid;

    /** Invalidates cached collision/selection geometry after jack or channel mutations. */
    public void invalidateGeometryCache() {
        geometryCacheValid = false;
        cachedCollisionBoxes = null;
        cachedUnionBox = null;
    }

    private long computeGeometryHash() {
        long h = 0x9E3779B97F4A7C15L ^ (getJackPortMask() & 0xFFFFFFFFL);
        h = Long.rotateLeft(h, 13) ^ channels.size();
        for (int i = 0; i < channels.size(); i++) {
            CableChannel ch = channels.get(i);
            long chBits = ((long) (ch.facePortMask & 0xFFFFFF) << 24) | ((long) (ch.octantMask & 0xFF) << 16)
                | (ch.internalEdgeMask & 0xFFFFL);
            h = Long.rotateLeft(h, 7) ^ chBits;
        }
        return h;
    }

    /** Returns all collision boxes for every Jack and CableChannel inside this block (cached). */
    public List<NetworkConduitGeometry.Box> collectAllCollisionBoxes() {
        long hash = computeGeometryHash();
        if (geometryCacheValid && cachedGeometryHash == hash && cachedCollisionBoxes != null) {
            return cachedCollisionBoxes;
        }
        List<NetworkConduitGeometry.Box> all = new ArrayList<NetworkConduitGeometry.Box>(16);
        int jackMask = getJackPortMask();
        for (int p = 0; p < jacks.length; p++) {
            if (jacks[p] != null) {
                all.add(NetworkConduitGeometry.jackBox(p));
            }
        }
        for (int i = 0; i < channels.size(); i++) {
            CableChannel ch = channels.get(i);
            all.addAll(
                NetworkConduitGeometry
                    .buildCableChannelBoxes(ch.facePortMask, ch.octantMask, ch.internalEdgeMask, jackMask));
        }
        NetworkConduitGeometry.Box union = null;
        if (!all.isEmpty()) {
            NetworkConduitGeometry.Box first = all.get(0);
            double minX = first.minX;
            double minY = first.minY;
            double minZ = first.minZ;
            double maxX = first.maxX;
            double maxY = first.maxY;
            double maxZ = first.maxZ;
            for (int i = 1; i < all.size(); i++) {
                NetworkConduitGeometry.Box b = all.get(i);
                if (b.minX < minX) minX = b.minX;
                if (b.minY < minY) minY = b.minY;
                if (b.minZ < minZ) minZ = b.minZ;
                if (b.maxX > maxX) maxX = b.maxX;
                if (b.maxY > maxY) maxY = b.maxY;
                if (b.maxZ > maxZ) maxZ = b.maxZ;
            }
            union = new NetworkConduitGeometry.Box(minX, minY, minZ, maxX, maxY, maxZ);
        }
        List<NetworkConduitGeometry.Box> unmodifiable = Collections.unmodifiableList(all);
        cachedCollisionBoxes = unmodifiable;
        cachedUnionBox = union;
        cachedGeometryHash = hash;
        geometryCacheValid = true;
        return unmodifiable;
    }

    /** Returns the cached union bounding box of all jacks and cable channels, or {@code null} if empty. */
    public NetworkConduitGeometry.Box getUnionCollisionBox() {
        collectAllCollisionBoxes();
        return cachedUnionBox;
    }

    /** Returns the bounding boxes belonging exclusively to the sub-part encoded in {@code subHit}. */
    public List<NetworkConduitGeometry.Box> collectBoxesForSubHit(int subHit) {
        NetworkConduitGeometry.PartType type = NetworkConduitGeometry.decodePartType(subHit);
        int index = NetworkConduitGeometry.decodePartIndex(subHit);
        if (type == NetworkConduitGeometry.PartType.JACK) {
            if (index >= 0 && index < jacks.length && jacks[index] != null) {
                return Collections.singletonList(NetworkConduitGeometry.jackBox(index));
            }
            return Collections.emptyList();
        }
        CableChannel ch = getChannel(index);
        if (ch == null) {
            return Collections.emptyList();
        }
        return NetworkConduitGeometry
            .buildCableChannelBoxes(ch.facePortMask, ch.octantMask, ch.internalEdgeMask, getJackPortMask());
    }

    /**
     * Raytraces a block-local ray {@code (sx, sy, sz) -> (ex, ey, ez)} against every individual
     * {@link JackPort} and {@link CableChannel} arm, hub, and internal bridge, returning the
     * closest hit (carrying exact {@code hitPortId}, {@code hitOctant}, and {@code hitEdgeId}) or
     * {@code null}.
     */
    public NetworkConduitGeometry.SubPartHit raytrace(double sx, double sy, double sz, double ex, double ey,
        double ez) {
        NetworkConduitGeometry.SubPartHit best = null;
        int jackMask = getJackPortMask();

        // 1. Test all JackPorts.
        for (int p = 0; p < jacks.length; p++) {
            if (jacks[p] == null) {
                continue;
            }
            NetworkConduitGeometry.Box box = NetworkConduitGeometry.jackBox(p);
            NetworkConduitGeometry.RayHit hit = NetworkConduitGeometry.raytraceBox(box, sx, sy, sz, ex, ey, ez);
            if (hit != null && (best == null || hit.t < best.t - 1.0e-9)) {
                best = new NetworkConduitGeometry.SubPartHit(
                    NetworkConduitGeometry.PartType.JACK,
                    p,
                    p,
                    NetworkConduitGeometry.octantForPort(p),
                    -1,
                    box,
                    hit.sideHit,
                    hit.hitX,
                    hit.hitY,
                    hit.hitZ,
                    hit.t);
            }
        }

        // 2. Test all CableChannels (each face arm, hub, and internal bridge individually).
        for (int i = 0; i < channels.size(); i++) {
            CableChannel ch = channels.get(i);
            int effOcts = ch.octantMask & 0xFF;
            int effEdges = sanitizeInternalEdges(effOcts, ch.internalEdgeMask);

            for (int p = 0; p < NetworkConduitGeometry.NUM_PORTS; p++) {
                int pBit = 1 << p;
                if ((ch.facePortMask & pBit) == 0) {
                    continue;
                }
                NetworkConduitGeometry.Box box = NetworkConduitGeometry.cableArmBox(p, (jackMask & pBit) != 0);
                NetworkConduitGeometry.RayHit hit = NetworkConduitGeometry.raytraceBox(box, sx, sy, sz, ex, ey, ez);
                if (hit != null && (best == null || hit.t < best.t - 1.0e-9)) {
                    best = new NetworkConduitGeometry.SubPartHit(
                        NetworkConduitGeometry.PartType.CABLE,
                        i,
                        p,
                        NetworkConduitGeometry.octantForPort(p),
                        -1,
                        box,
                        hit.sideHit,
                        hit.hitX,
                        hit.hitY,
                        hit.hitZ,
                        hit.t);
                }
            }

            for (int o = 0; o < NetworkConduitGeometry.NUM_OCTANTS; o++) {
                if ((effOcts & (1 << o)) == 0) {
                    continue;
                }
                NetworkConduitGeometry.Box box = NetworkConduitGeometry.octantHubBox(o);
                NetworkConduitGeometry.RayHit hit = NetworkConduitGeometry.raytraceBox(box, sx, sy, sz, ex, ey, ez);
                if (hit != null && (best == null || hit.t < best.t - 1.0e-9)) {
                    best = new NetworkConduitGeometry.SubPartHit(
                        NetworkConduitGeometry.PartType.CABLE,
                        i,
                        -1,
                        o,
                        -1,
                        box,
                        hit.sideHit,
                        hit.hitX,
                        hit.hitY,
                        hit.hitZ,
                        hit.t);
                }
            }

            for (int e = 0; e < NetworkConduitGeometry.NUM_INTERNAL_EDGES; e++) {
                if ((effEdges & (1 << e)) == 0) {
                    continue;
                }
                NetworkConduitGeometry.Box box = NetworkConduitGeometry.octantBridgeBox(e);
                NetworkConduitGeometry.RayHit hit = NetworkConduitGeometry.raytraceBox(box, sx, sy, sz, ex, ey, ez);
                if (hit != null && (best == null || hit.t < best.t - 1.0e-9)) {
                    int octA = NetworkConduitGeometry.internalEdgeOctantA(e);
                    int octB = NetworkConduitGeometry.internalEdgeOctantB(e);
                    int hitOct = nearestEndpointOctant(octA, octB, hit.hitX, hit.hitY, hit.hitZ);
                    best = new NetworkConduitGeometry.SubPartHit(
                        NetworkConduitGeometry.PartType.CABLE,
                        i,
                        -1,
                        hitOct,
                        e,
                        box,
                        hit.sideHit,
                        hit.hitX,
                        hit.hitY,
                        hit.hitZ,
                        hit.t);
                }
            }
        }
        return best;
    }

    /**
     * Fallback sub-part lookup near a block-local hit point {@code (hitX, hitY, hitZ)} on
     * {@code side} when a server-side look-vector raytrace misses (e.g. latency head-turn).
     */
    public NetworkConduitGeometry.SubPartHit findNearSubPartHit(int side, double hitX, double hitY, double hitZ) {
        double bestDistSq = Double.POSITIVE_INFINITY;
        NetworkConduitGeometry.SubPartHit best = null;
        // Account for C08PacketPlayerBlockPlacement 1/16 quantization while staying well below the 5/16 lane gap.
        double maxDistSq = 0.11 * 0.11;
        int jackMask = getJackPortMask();

        for (int p = 0; p < jacks.length; p++) {
            if (jacks[p] == null) {
                continue;
            }
            NetworkConduitGeometry.Box box = NetworkConduitGeometry.jackBox(p);
            double d2 = distSqPointToBox(hitX, hitY, hitZ, box);
            if (d2 <= maxDistSq && d2 < bestDistSq) {
                bestDistSq = d2;
                best = new NetworkConduitGeometry.SubPartHit(
                    NetworkConduitGeometry.PartType.JACK,
                    p,
                    p,
                    NetworkConduitGeometry.octantForPort(p),
                    -1,
                    box,
                    side,
                    hitX,
                    hitY,
                    hitZ,
                    0.0);
            }
        }

        for (int i = 0; i < channels.size(); i++) {
            CableChannel ch = channels.get(i);
            int effOcts = ch.octantMask & 0xFF;
            int effEdges = sanitizeInternalEdges(effOcts, ch.internalEdgeMask);

            for (int p = 0; p < NetworkConduitGeometry.NUM_PORTS; p++) {
                int pBit = 1 << p;
                if ((ch.facePortMask & pBit) == 0) {
                    continue;
                }
                NetworkConduitGeometry.Box box = NetworkConduitGeometry.cableArmBox(p, (jackMask & pBit) != 0);
                double d2 = distSqPointToBox(hitX, hitY, hitZ, box);
                if (d2 <= maxDistSq && d2 < bestDistSq) {
                    bestDistSq = d2;
                    best = new NetworkConduitGeometry.SubPartHit(
                        NetworkConduitGeometry.PartType.CABLE,
                        i,
                        p,
                        NetworkConduitGeometry.octantForPort(p),
                        -1,
                        box,
                        side,
                        hitX,
                        hitY,
                        hitZ,
                        0.0);
                }
            }

            for (int o = 0; o < NetworkConduitGeometry.NUM_OCTANTS; o++) {
                if ((effOcts & (1 << o)) == 0) {
                    continue;
                }
                NetworkConduitGeometry.Box box = NetworkConduitGeometry.octantHubBox(o);
                double d2 = distSqPointToBox(hitX, hitY, hitZ, box);
                if (d2 <= maxDistSq && d2 < bestDistSq) {
                    bestDistSq = d2;
                    best = new NetworkConduitGeometry.SubPartHit(
                        NetworkConduitGeometry.PartType.CABLE,
                        i,
                        -1,
                        o,
                        -1,
                        box,
                        side,
                        hitX,
                        hitY,
                        hitZ,
                        0.0);
                }
            }

            for (int e = 0; e < NetworkConduitGeometry.NUM_INTERNAL_EDGES; e++) {
                if ((effEdges & (1 << e)) == 0) {
                    continue;
                }
                NetworkConduitGeometry.Box box = NetworkConduitGeometry.octantBridgeBox(e);
                double d2 = distSqPointToBox(hitX, hitY, hitZ, box);
                if (d2 <= maxDistSq && d2 < bestDistSq) {
                    bestDistSq = d2;
                    int octA = NetworkConduitGeometry.internalEdgeOctantA(e);
                    int octB = NetworkConduitGeometry.internalEdgeOctantB(e);
                    int hitOct = nearestEndpointOctant(octA, octB, hitX, hitY, hitZ);
                    best = new NetworkConduitGeometry.SubPartHit(
                        NetworkConduitGeometry.PartType.CABLE,
                        i,
                        -1,
                        hitOct,
                        e,
                        box,
                        side,
                        hitX,
                        hitY,
                        hitZ,
                        0.0);
                }
            }
        }
        return best;
    }

    private static int nearestEndpointOctant(int octA, int octB, double hx, double hy, double hz) {
        int pOct = NetworkConduitGeometry.octantForPoint(hx, hy, hz);
        if (pOct == octA || pOct == octB) {
            return pOct;
        }
        double dAx = hx - NetworkConduitGeometry.octantCenterX(octA);
        double dAy = hy - NetworkConduitGeometry.octantCenterY(octA);
        double dAz = hz - NetworkConduitGeometry.octantCenterZ(octA);
        double dBx = hx - NetworkConduitGeometry.octantCenterX(octB);
        double dBy = hy - NetworkConduitGeometry.octantCenterY(octB);
        double dBz = hz - NetworkConduitGeometry.octantCenterZ(octB);
        double distA = dAx * dAx + dAy * dAy + dAz * dAz;
        double distB = dBx * dBx + dBy * dBy + dBz * dBz;
        return (distA <= distB) ? octA : octB;
    }

    private static double distSqPointToBox(double px, double py, double pz, NetworkConduitGeometry.Box b) {
        double dx = (px < b.minX) ? (b.minX - px) : ((px > b.maxX) ? (px - b.maxX) : 0.0);
        double dy = (py < b.minY) ? (b.minY - py) : ((py > b.maxY) ? (py - b.maxY) : 0.0);
        double dz = (pz < b.minZ) ? (b.minZ - pz) : ((pz > b.maxZ) ? (pz - b.maxZ) : 0.0);
        return dx * dx + dy * dy + dz * dz;
    }

    // -------------------------------------------------------------------------
    // NBT Persistence & Client Sync
    // -------------------------------------------------------------------------

    @Override
    public void writeToNBT(NBTTagCompound tag) {
        super.writeToNBT(tag);
        writeConduitData(tag, true);
    }

    @Override
    public void readFromNBT(NBTTagCompound tag) {
        super.readFromNBT(tag);
        readConduitData(tag, true);
    }

    public void writeConduitData(NBTTagCompound tag, boolean includeNodes) {
        NBTTagList chList = new NBTTagList();
        for (int i = 0; i < channels.size(); i++) {
            NBTTagCompound ct = new NBTTagCompound();
            channels.get(i)
                .writeToNBT(ct, includeNodes);
            chList.appendTag(ct);
        }
        tag.setTag(NBT_CHANNELS, chList);

        NBTTagList jackList = new NBTTagList();
        for (int p = 0; p < jacks.length; p++) {
            if (jacks[p] != null) {
                NBTTagCompound jt = new NBTTagCompound();
                jacks[p].writeToNBT(jt, includeNodes);
                jackList.appendTag(jt);
            }
        }
        tag.setTag(NBT_JACKS, jackList);
        tag.setInteger(NBT_EXT_CONN_MASK, externalConnectedPortMask & 0x00FF_FFFF);
    }

    public void readConduitData(NBTTagCompound tag, boolean includeNodes) {
        invalidateGeometryCache();
        if (includeNodes) {
            disposeAllNodes();
        }
        channels.clear();
        for (int p = 0; p < jacks.length; p++) {
            jacks[p] = null;
        }

        if (tag.hasKey(NBT_CHANNELS, Constants.NBT.TAG_LIST)) {
            NBTTagList chList = tag.getTagList(NBT_CHANNELS, Constants.NBT.TAG_COMPOUND);
            int limit = Math.min(chList.tagCount(), NetworkConduitGeometry.MAX_CABLE_CHANNELS);
            for (int i = 0; i < limit; i++) {
                channels.add(CableChannel.readFromNBT(chList.getCompoundTagAt(i), includeNodes));
            }
        }
        if (tag.hasKey(NBT_JACKS, Constants.NBT.TAG_LIST)) {
            NBTTagList jackList = tag.getTagList(NBT_JACKS, Constants.NBT.TAG_COMPOUND);
            for (int i = 0; i < jackList.tagCount(); i++) {
                NBTTagCompound jt = jackList.getCompoundTagAt(i);
                int pid = jt.getByte(NBT_PORT_ID) & 0xFF;
                if (pid >= 0 && pid < jacks.length) {
                    JackPort jp = new JackPort((byte) pid);
                    jp.linked = jt.getBoolean(NBT_LINKED);
                    if (includeNodes) {
                        jp.loadNodesFromNBT(jt);
                    }
                    jacks[pid] = jp;
                }
            }
        }
        externalConnectedPortMask = tag.getInteger(NBT_EXT_CONN_MASK) & 0x00FF_FFFF;
    }

    @Override
    public net.minecraft.network.Packet getDescriptionPacket() {
        NBTTagCompound sync = new NBTTagCompound();
        writeConduitData(sync, false);
        return new S35PacketUpdateTileEntity(xCoord, yCoord, zCoord, 1, sync);
    }

    @Override
    @SideOnly(Side.CLIENT)
    public void onDataPacket(NetworkManager net, S35PacketUpdateTileEntity pkt) {
        if (pkt != null && pkt.func_148857_g() != null) {
            readConduitData(pkt.func_148857_g(), false);
            if (worldObj != null) {
                worldObj.markBlockRangeForRenderUpdate(xCoord, yCoord, zCoord, xCoord, yCoord, zCoord);
            }
        }
    }
}
