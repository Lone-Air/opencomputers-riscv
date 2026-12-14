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
import net.minecraftforge.common.util.Constants;
import net.minecraftforge.common.util.ForgeDirection;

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
            this.facePortMask = facePortMask & 0x00FF_FFFF;
            this.octantMask = octantMask;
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
            byte col = tag.hasKey(NBT_COLOR) ? (byte) (tag.getByte(NBT_COLOR) & 15)
                : NetworkConduitGeometry.DEFAULT_CABLE_COLOR;
            CableChannel ch = new CableChannel(fMask, oMask, col);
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

    // -------------------------------------------------------------------------
    // Mutations (Placement, L-Bend, Toggle, Dye, Removal)
    // -------------------------------------------------------------------------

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
            return NetworkConduitGeometry.buildCableChannelBoxes(mask, bit1 | bit2, jackMask);
        }

        CableChannel existing = findChannelForOctant(o1);
        if (existing != null) {
            int entryBit = NetworkConduitGeometry.portBit(entryPort);
            if ((existing.facePortMask & entryBit) != 0) {
                return Collections.emptyList();
            }
            int simFaceMask = existing.facePortMask | entryBit;
            int simOctMask = existing.octantMask & 0xFF;
            int trimPort = findUnusedStraightTailPort(simFaceMask, simOctMask, o1);
            if (trimPort >= 0) {
                int otherOct = NetworkConduitGeometry.octantForPort(trimPort);
                simFaceMask &= ~NetworkConduitGeometry.portBit(trimPort);
                simOctMask &= ~NetworkConduitGeometry.octantBit(otherOct);
            }
            return NetworkConduitGeometry.buildCableChannelBoxes(simFaceMask, simOctMask, jackMask);
        }

        if ((occupied & bit1) == 0 && channels.size() < NetworkConduitGeometry.MAX_CABLE_CHANNELS) {
            return NetworkConduitGeometry
                .buildCableChannelBoxes(NetworkConduitGeometry.portBit(entryPort), bit1, jackMask);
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
        int trimPort = findUnusedStraightTailPort(ch.facePortMask, ch.octantMask & 0xFF, bentOctant);
        if (trimPort < 0) {
            return;
        }
        int otherOct = NetworkConduitGeometry.octantForPort(trimPort);
        ch.facePortMask &= ~NetworkConduitGeometry.portBit(trimPort);
        ch.octantMask = (byte) ((ch.octantMask & 0xFF) & ~NetworkConduitGeometry.octantBit(otherOct));
    }

    private int findUnusedStraightTailPort(int facePortMask, int octMask, int bentOctant) {
        if (Integer.bitCount(octMask) != 2 || Integer.bitCount(facePortMask) != 3) {
            return -1;
        }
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
        return NetworkConduitGeometry.buildCableChannelBoxes(nextFaceMask, nextOctMask, getJackPortMask());
    }

    /**
     * Toggles a cable arm on {@code face} for {@code channelIndex} (used by Shift+Right-Click with
     * bare hand to disconnect/reconnect arms or Shift+Right-Click with a Patch Cable to bend).
     */
    public boolean toggleCableArm(int channelIndex, ForgeDirection face, int preferredOctant) {
        long nextState = computeToggledCableState(channelIndex, face, preferredOctant);
        if (nextState < 0L) {
            return false;
        }
        CableChannel ch = getChannel(channelIndex);
        ch.facePortMask = (int) (nextState & 0x00FF_FFFFL);
        ch.octantMask = (byte) ((nextState >>> 24) & 0xFFL);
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
            port = NetworkConduitGeometry.portForOctantOnFace(nextOct, face);
            if (port < 0) {
                return -1L;
            }
            faceMask |= NetworkConduitGeometry.portBit(port);
        } else {
            int portBit = NetworkConduitGeometry.portBit(port);
            if ((faceMask & portBit) != 0) {
                faceMask &= ~portBit;
                octMask = prunePortlessLeafOctants(faceMask, octMask);
            } else {
                faceMask |= portBit;
            }
        }
        return (((long) (octMask & 0xFF)) << 24) | (faceMask & 0x00FF_FFFFL);
    }

    private static int prunePortlessLeafOctants(int faceMask, int octMask) {
        int cur = octMask & 0xFF;
        boolean changed = true;
        while (changed && Integer.bitCount(cur) > 1) {
            changed = false;
            for (int o = 0; o < NetworkConduitGeometry.NUM_OCTANTS; o++) {
                int bit = 1 << o;
                if ((cur & bit) == 0 || octantHasAnyPort(faceMask, o)) {
                    continue;
                }
                int deg = 0;
                if ((cur & (1 << (o ^ 1))) != 0) {
                    deg++;
                }
                if ((cur & (1 << (o ^ 2))) != 0) {
                    deg++;
                }
                if ((cur & (1 << (o ^ 4))) != 0) {
                    deg++;
                }
                if (deg <= 1) {
                    cur &= ~bit;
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
                        if (cur != null && !targets.contains(cur)) {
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

    /** Returns all collision boxes for every Jack and CableChannel inside this block. */
    public List<NetworkConduitGeometry.Box> collectAllCollisionBoxes() {
        List<NetworkConduitGeometry.Box> all = new ArrayList<NetworkConduitGeometry.Box>(16);
        int jackMask = getJackPortMask();
        for (int p = 0; p < jacks.length; p++) {
            if (jacks[p] != null) {
                all.add(NetworkConduitGeometry.jackBox(p));
            }
        }
        for (int i = 0; i < channels.size(); i++) {
            CableChannel ch = channels.get(i);
            all.addAll(NetworkConduitGeometry.buildCableChannelBoxes(ch.facePortMask, ch.octantMask, jackMask));
        }
        return all;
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
        return NetworkConduitGeometry.buildCableChannelBoxes(ch.facePortMask, ch.octantMask, getJackPortMask());
    }

    /**
     * Raytraces a block-local ray {@code (sx, sy, sz) -> (ex, ey, ez)} against every individual
     * {@link JackPort} and {@link CableChannel} segment, returning the closest hit or {@code null}.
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
            if (hit != null && (best == null || hit.t < best.t)) {
                best = new NetworkConduitGeometry.SubPartHit(
                    NetworkConduitGeometry.PartType.JACK,
                    p,
                    p,
                    box,
                    hit.sideHit,
                    hit.hitX,
                    hit.hitY,
                    hit.hitZ,
                    hit.t);
            }
        }

        // 2. Test all CableChannels (each hub, bridge, and arm individually so hitPortId is accurate).
        for (int i = 0; i < channels.size(); i++) {
            CableChannel ch = channels.get(i);
            List<NetworkConduitGeometry.Box> boxes = NetworkConduitGeometry
                .buildCableChannelBoxes(ch.facePortMask, ch.octantMask, jackMask);
            for (int bIdx = 0; bIdx < boxes.size(); bIdx++) {
                NetworkConduitGeometry.Box box = boxes.get(bIdx);
                NetworkConduitGeometry.RayHit hit = NetworkConduitGeometry.raytraceBox(box, sx, sy, sz, ex, ey, ez);
                if (hit != null && (best == null || hit.t < best.t)) {
                    int hitPort = resolvePortNearHit(ch, hit.sideHit, hit.hitX, hit.hitY, hit.hitZ);
                    best = new NetworkConduitGeometry.SubPartHit(
                        NetworkConduitGeometry.PartType.CABLE,
                        i,
                        hitPort,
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
            List<NetworkConduitGeometry.Box> boxes = NetworkConduitGeometry
                .buildCableChannelBoxes(ch.facePortMask, ch.octantMask, jackMask);
            for (int bIdx = 0; bIdx < boxes.size(); bIdx++) {
                NetworkConduitGeometry.Box box = boxes.get(bIdx);
                double d2 = distSqPointToBox(hitX, hitY, hitZ, box);
                if (d2 <= maxDistSq && d2 < bestDistSq) {
                    bestDistSq = d2;
                    int hitPort = resolvePortNearHit(ch, side, hitX, hitY, hitZ);
                    best = new NetworkConduitGeometry.SubPartHit(
                        NetworkConduitGeometry.PartType.CABLE,
                        i,
                        hitPort,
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

    private static double distSqPointToBox(double px, double py, double pz, NetworkConduitGeometry.Box b) {
        double dx = (px < b.minX) ? (b.minX - px) : ((px > b.maxX) ? (px - b.maxX) : 0.0);
        double dy = (py < b.minY) ? (b.minY - py) : ((py > b.maxY) ? (py - b.maxY) : 0.0);
        double dz = (pz < b.minZ) ? (b.minZ - pz) : ((pz > b.maxZ) ? (pz - b.maxZ) : 0.0);
        return dx * dx + dy * dy + dz * dz;
    }

    private static int resolvePortNearHit(CableChannel ch, int sideHit, double hx, double hy, double hz) {
        ForgeDirection face = ForgeDirection.getOrientation(sideHit);
        if (face != ForgeDirection.UNKNOWN) {
            int q = NetworkConduitGeometry.quadrantForFace(face, hx, hy, hz);
            int candidate = NetworkConduitGeometry.portId(face, q);
            if ((ch.facePortMask & NetworkConduitGeometry.portBit(candidate)) != 0) {
                return candidate;
            }
        }
        int oct = ((hx >= 0.5) ? 1 : 0) | ((hy >= 0.5) ? 2 : 0) | ((hz >= 0.5) ? 4 : 0);
        if (face != ForgeDirection.UNKNOWN) {
            int octPort = NetworkConduitGeometry.portForOctantOnFace(oct, face);
            if (octPort >= 0 && (ch.facePortMask & NetworkConduitGeometry.portBit(octPort)) != 0) {
                return octPort;
            }
        }
        return -1;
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
    public void onDataPacket(NetworkManager net, S35PacketUpdateTileEntity pkt) {
        if (pkt != null && pkt.func_148857_g() != null) {
            readConduitData(pkt.func_148857_g(), false);
            if (worldObj != null) {
                worldObj.markBlockRangeForRenderUpdate(xCoord, yCoord, zCoord, xCoord, yCoord, zCoord);
            }
        }
    }
}
