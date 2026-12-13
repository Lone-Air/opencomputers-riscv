package com.ocriscv.net;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

import net.minecraft.nbt.NBTTagCompound;

import com.ocriscv.OcRiscVConfig;

import li.cil.oc.api.API;
import li.cil.oc.api.Network;
import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.network.Environment;
import li.cil.oc.api.network.Message;
import li.cil.oc.api.network.Node;
import li.cil.oc.api.network.Packet;
import li.cil.oc.api.network.Visibility;

/**
 * Private non-component OpenComputers {@link Environment} attached to a RISC-V VM's
 * {@code machine.node()} whenever an OC Internet Card is installed and
 * {@link OcRiscVConfig#enableInGameVirtualLan} is enabled.
 *
 * <p>
 * Bridges raw L2 Ethernet II frames (VM &lt;-&gt; VM) and native OC modem packets (VM &lt;-&gt; OC
 * Lua {@code component.modem}) transparently across Patch Cables, Network Jacks, OC Switches, and
 * OC Relays (wired, wireless, and linked cards) while using <b>0 component slots</b> and requiring
 * <b>no OC Network Card</b> inside the VM.
 *
 * <p>
 * Thread-safety guarantee:
 * <ul>
 * <li>TX methods ({@link #enqueueEthernetFrame(byte[])},
 * {@link #sendModemPacket(String, int, Object[])}) may be called from the vCPU worker thread; they
 * NEVER call {@code Node.sendToReachable(...)} directly, instead enqueuing into a bounded lock-free
 * queue (cap {@value #MAX_TX_QUEUE_SIZE}) drained strictly on the Minecraft Server Thread via
 * {@link #drainTxOnServerThread(int)}.</li>
 * <li>RX ({@link #onMessage(Message)}) runs on the Minecraft Server Thread, performs 256-entry ring
 * deduplication and MAC/peer learning, copies payloads into {@link UserModeNetStack}'s lock-free RX
 * queue, and immediately wakes vCPU hart 0 via the configured wake callback.</li>
 * </ul>
 *
 * <p>
 * Strictly dedicated-server safe (zero client or LWJGL imports).
 */
public final class OcVmNetEndpoint implements Environment, OcModemBridge.PacketSender {

    /** String magic header at {@code packet.data[0]} (avoids ComputerCraft {@code Double} quirk). */
    public static final String ETH_MAGIC = "OCETH1";
    public static final String MSG_NETWORK_MESSAGE = "network.message";

    public static final int MAX_TX_QUEUE_SIZE = 256;
    public static final int MAX_ETH_FRAME_BYTES = 1536;
    public static final int DEDUP_CACHE_SIZE = 256;
    public static final int MAC_TABLE_MAX_ENTRIES = 512;
    public static final long MAC_TABLE_TTL_MS = 60_000L;

    private static final String NBT_VM_NET_NODE = "vmNetNode";

    /** Receiver callback for inbound L2 Ethernet II frames delivered on the Server Thread. */
    public interface EthRxSink {

        void onLanEthFrameReceived(byte[] rawEthFrame);
    }

    private static final class PendingTxPacket {

        final String destAddrOrNull;
        final int port;
        final Object[] data;
        final int ethFrameId; // >0 if OCETH1 Ethernet frame

        PendingTxPacket(String destAddrOrNull, int port, Object[] data, int ethFrameId) {
            this.destAddrOrNull = destAddrOrNull;
            this.port = port;
            this.data = data;
            this.ethFrameId = ethFrameId;
        }
    }

    private static final class LearnedMac {

        final String ocAddr;
        long lastSeenMs;

        LearnedMac(String ocAddr, long lastSeenMs) {
            this.ocAddr = ocAddr;
            this.lastSeenMs = lastSeenMs;
        }
    }

    private static final class LearnedPeer {

        final String ocAddr;
        int ipv4;
        byte[] mac;
        long lastSeenMs;

        LearnedPeer(String ocAddr, int ipv4, byte[] mac, long lastSeenMs) {
            this.ocAddr = ocAddr;
            this.ipv4 = ipv4;
            this.mac = mac;
            this.lastSeenMs = lastSeenMs;
        }
    }

    private static final class DedupKey {

        final String sourceAddr;
        final int frameId;

        DedupKey(String sourceAddr, int frameId) {
            this.sourceAddr = sourceAddr;
            this.frameId = frameId;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof DedupKey)) {
                return false;
            }
            DedupKey other = (DedupKey) o;
            return frameId == other.frameId
                && (sourceAddr == null ? other.sourceAddr == null : sourceAddr.equals(other.sourceAddr));
        }

        @Override
        public int hashCode() {
            return 31 * (sourceAddr != null ? sourceAddr.hashCode() : 0) + frameId;
        }
    }

    private final EthRxSink ethRxSink;
    private final Runnable rxWakeCallback;
    private volatile OcModemBridge modemBridge;

    private Node node;
    private Node attachedMachineNode;
    private NBTTagCompound savedNodeNbt;
    private volatile String cachedNodeAddress;
    private volatile boolean active;

    private final ConcurrentLinkedQueue<PendingTxPacket> txQueue = new ConcurrentLinkedQueue<PendingTxPacket>();
    private final AtomicInteger txQueueSize = new AtomicInteger(0);
    private final AtomicInteger frameIdSeq = new AtomicInteger(1);

    private final Object stateLock = new Object();
    private final LinkedHashMap<Long, LearnedMac> macTable = new LinkedHashMap<Long, LearnedMac>(64, 0.75f, true) {

        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, LearnedMac> eldest) {
            return size() > MAC_TABLE_MAX_ENTRIES;
        }
    };
    private final LinkedHashMap<String, LearnedPeer> peersByAddr = new LinkedHashMap<String, LearnedPeer>(
        32,
        0.75f,
        true) {

        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<String, LearnedPeer> eldest) {
            return size() > MAC_TABLE_MAX_ENTRIES;
        }
    };
    private final LinkedHashMap<DedupKey, Boolean> dedupCache = new LinkedHashMap<DedupKey, Boolean>(
        DEDUP_CACHE_SIZE + 16,
        0.75f,
        true) {

        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<DedupKey, Boolean> eldest) {
            return size() > DEDUP_CACHE_SIZE;
        }
    };

    private long broadcastWindowStartMs;
    private int broadcastWindowCount;

    public OcVmNetEndpoint(EthRxSink ethRxSink, Runnable rxWakeCallback) {
        if (ethRxSink == null) {
            throw new IllegalArgumentException("ethRxSink must not be null");
        }
        this.ethRxSink = ethRxSink;
        this.rxWakeCallback = rxWakeCallback;
    }

    public void setModemBridge(OcModemBridge modemBridge) {
        this.modemBridge = modemBridge;
    }

    public OcModemBridge getModemBridge() {
        return modemBridge;
    }

    @Override
    public Node node() {
        return node;
    }

    @Override
    public String getLocalAddress() {
        Node n = this.node;
        if (n != null && n.address() != null) {
            return n.address();
        }
        String cached = this.cachedNodeAddress;
        if (cached != null && !cached.isEmpty()) {
            return cached;
        }
        if (savedNodeNbt != null && savedNodeNbt.hasKey("address")) {
            return savedNodeNbt.getString("address");
        }
        return null;
    }

    @Override
    public boolean isActive() {
        return active;
    }

    public boolean isAttachedToNetwork() {
        Node n = this.node;
        return active && n != null && n.network() != null;
    }

    /**
     * Attaches this private non-component {@link Visibility#Network} node to
     * {@code machine.node()} (MUST be invoked on the Minecraft Server Thread).
     */
    public void attachToMachine(Machine machine) {
        if (machine == null) {
            return;
        }
        attachToNode(machine.node());
    }

    /**
     * Attaches this private non-component {@link Visibility#Network} node to an explicit host OC
     * {@link Node} (MUST be invoked on the Minecraft Server Thread; also usable in standalone tests).
     */
    public void attachToNode(Node machineNode) {
        if (API.network == null) {
            return;
        }
        if (node == null) {
            Node created = Network.newNode(this, Visibility.Network)
                .create();
            if (created == null) {
                return;
            }
            if (savedNodeNbt != null) {
                created.load(savedNodeNbt);
            }
            node = created;
            cachedNodeAddress = node.address();
            Network.joinNewNetwork(node);
        }
        if (machineNode != null) {
            if (attachedMachineNode != null && attachedMachineNode != machineNode) {
                attachedMachineNode.disconnect(node);
            }
            if (machineNode.network() == null) {
                Network.joinNewNetwork(machineNode);
            }
            if (!machineNode.isNeighborOf(node)) {
                machineNode.connect(node);
            }
            attachedMachineNode = machineNode;
        }
        cachedNodeAddress = node.address();
        active = true;
    }

    /**
     * Immediately mutes this endpoint and clears outbound queues without touching the OpenComputers
     * network graph (safe to call from any thread when deferring {@link #detach(boolean)} to the
     * Minecraft Server Thread).
     */
    public void muteImmediate(boolean sendBridgeResets) {
        active = false;
        txQueue.clear();
        txQueueSize.set(0);
        OcModemBridge bridge = this.modemBridge;
        if (bridge != null) {
            bridge.reset(sendBridgeResets);
        }
    }

    /**
     * Detaches and mutes this endpoint (e.g. Internet Card hot-removed or VM stopped), preserving
     * its persisted OC node UUID so hot-reinserting restores the exact same address. MUST be called
     * on the Minecraft Server Thread (or during VM close).
     */
    public void detach(boolean sendBridgeResets) {
        muteImmediate(sendBridgeResets);
        if (node != null) {
            NBTTagCompound saved = new NBTTagCompound();
            node.save(saved);
            savedNodeNbt = saved;
            cachedNodeAddress = node.address();
            if (attachedMachineNode != null) {
                attachedMachineNode.disconnect(node);
                attachedMachineNode = null;
            }
            node.remove();
            node = null;
        }
    }

    public void save(NBTTagCompound tag) {
        if (tag == null) {
            return;
        }
        if (node != null) {
            NBTTagCompound nt = new NBTTagCompound();
            node.save(nt);
            savedNodeNbt = nt;
            cachedNodeAddress = node.address();
            tag.setTag(NBT_VM_NET_NODE, nt.copy());
        } else if (savedNodeNbt != null) {
            tag.setTag(NBT_VM_NET_NODE, savedNodeNbt.copy());
        }
    }

    public void load(NBTTagCompound tag) {
        if (tag == null || !tag.hasKey(NBT_VM_NET_NODE)) {
            return;
        }
        savedNodeNbt = (NBTTagCompound) tag.getCompoundTag(NBT_VM_NET_NODE)
            .copy();
        if (savedNodeNbt.hasKey("address")) {
            cachedNodeAddress = savedNodeNbt.getString("address");
        }
    }

    // -------------------------------------------------------------------------
    // Lock-Free Worker-Thread TX Enqueue (NEVER calls Node.sendToReachable!)
    // -------------------------------------------------------------------------

    /**
     * Enqueues a raw L2 Ethernet II frame from the guest NIC for server-thread transmission over
     * OpenComputers {@code "network.message"} (port {@link OcRiscVConfig#virtualLanOcPort}).
     */
    public boolean enqueueEthernetFrame(byte[] rawEthFrame) {
        if (!active || rawEthFrame == null || rawEthFrame.length < NetPacketUtil.ETH_HEADER_LEN
            || rawEthFrame.length > MAX_ETH_FRAME_BYTES) {
            return false;
        }
        if (txQueueSize.get() >= MAX_TX_QUEUE_SIZE) {
            return false;
        }

        boolean isBroadcastOrMulticast = (rawEthFrame[0] & 1) != 0;
        String destAddr = null;
        if (isBroadcastOrMulticast) {
            if (!tryConsumeBroadcastBudget()) {
                return false;
            }
        } else {
            long dstMacKey = macToLong(rawEthFrame, 0);
            destAddr = lookupMacTarget(dstMacKey);
            if (destAddr == null && !tryConsumeBroadcastBudget()) {
                return false;
            }
        }

        byte[] copy = Arrays.copyOf(rawEthFrame, rawEthFrame.length);
        int frameId = frameIdSeq.getAndIncrement();
        if (frameId <= 0) {
            frameId = frameIdSeq.incrementAndGet() & 0x7FFF_FFFF;
            if (frameId == 0) {
                frameId = 1;
            }
        }
        int ocPort = OcRiscVConfig.getVirtualLanOcPortClamped();
        Object[] payload = new Object[] { ETH_MAGIC, Integer.valueOf(frameId), copy };
        return offerTxPacket(new PendingTxPacket(destAddr, ocPort, payload, frameId));
    }

    @Override
    public boolean sendModemPacket(String destAddrOrNull, int port, Object[] data) {
        if (!active || port < 1 || port > 65535) {
            return false;
        }
        if (txQueueSize.get() >= MAX_TX_QUEUE_SIZE) {
            return false;
        }
        Object[] safeData = (data != null) ? Arrays.copyOf(data, data.length) : new Object[0];
        if (safeData.length > OcModemBridge.MAX_OC_PACKET_PARTS
            || OcModemBridge.computeOcPacketSize(safeData) > OcModemBridge.MAX_OC_PACKET_SIZE) {
            return false;
        }
        return offerTxPacket(new PendingTxPacket(destAddrOrNull, port, safeData, 0));
    }

    private boolean offerTxPacket(PendingTxPacket pkt) {
        if (txQueueSize.incrementAndGet() > MAX_TX_QUEUE_SIZE) {
            txQueueSize.decrementAndGet();
            return false;
        }
        txQueue.offer(pkt);
        return true;
    }

    private boolean tryConsumeBroadcastBudget() {
        int limit = OcRiscVConfig.getMaxLanBroadcastPerSecClamped();
        long now = System.currentTimeMillis();
        synchronized (stateLock) {
            if (now - broadcastWindowStartMs >= 1000L) {
                broadcastWindowStartMs = now;
                broadcastWindowCount = 0;
            }
            if (broadcastWindowCount >= limit) {
                return false;
            }
            broadcastWindowCount++;
            return true;
        }
    }

    /**
     * Drains up to {@code maxPackets} queued outbound OC packets strictly on the Minecraft Server
     * Thread, calling {@code node.sendToReachable("network.message", packet)}.
     *
     * @return number of OC packets transmitted during this tick
     */
    public int drainTxOnServerThread(int maxPackets) {
        if (!active || node == null || node.network() == null || API.network == null || maxPackets <= 0) {
            return 0;
        }
        String srcAddr = node.address();
        if (srcAddr == null) {
            return 0;
        }
        int sent = 0;
        while (sent < maxPackets) {
            PendingTxPacket item = txQueue.poll();
            if (item == null) {
                break;
            }
            txQueueSize.decrementAndGet();
            if (item.ethFrameId > 0) {
                recordDedupSeen(srcAddr, item.ethFrameId);
            }
            Packet ocPacket = Network.newPacket(srcAddr, item.destAddrOrNull, item.port, item.data);
            if (ocPacket != null) {
                node.sendToReachable(MSG_NETWORK_MESSAGE, ocPacket);
                sent++;
            }
        }
        return sent;
    }

    public int getPendingTxCount() {
        return Math.max(0, txQueueSize.get());
    }

    // -------------------------------------------------------------------------
    // OC Environment RX (Runs on Minecraft Server Thread)
    // -------------------------------------------------------------------------

    @Override
    public void onConnect(Node other) {}

    @Override
    public void onDisconnect(Node other) {}

    @Override
    public void onMessage(Message message) {
        if (!active || node == null || message == null) {
            return;
        }
        if (!MSG_NETWORK_MESSAGE.equals(message.name())) {
            return;
        }
        if (message.source() == node) {
            return;
        }
        Object[] msgData = message.data();
        if (msgData == null || msgData.length < 1 || !(msgData[0] instanceof Packet)) {
            return;
        }
        Packet pkt = (Packet) msgData[0];
        String localAddr = node.address();
        if (localAddr != null && localAddr.equals(pkt.source())) {
            return;
        }
        String dest = pkt.destination();
        if (dest != null && !dest.isEmpty() && localAddr != null && !localAddr.equals(dest)) {
            return;
        }

        double distance = 0.0;
        if (msgData.length >= 2 && msgData[1] instanceof Number) {
            distance = ((Number) msgData[1]).doubleValue();
        }

        int lanPort = OcRiscVConfig.getVirtualLanOcPortClamped();
        Object[] data = pkt.data();
        if (pkt.port() == lanPort && isVirtualLanEthPayload(data)) {
            int frameId = ((Number) data[1]).intValue();
            if (!markDedupIfUnseen(pkt.source(), frameId)) {
                return; // Duplicate frame from redundant multi-switch ring.
            }
            byte[] raw = (byte[]) data[2];
            if (raw.length < NetPacketUtil.ETH_HEADER_LEN || raw.length > MAX_ETH_FRAME_BYTES) {
                return;
            }
            byte[] ethCopy = Arrays.copyOf(raw, raw.length);
            learnPeerFromInboundEth(pkt.source(), ethCopy);
            ethRxSink.onLanEthFrameReceived(ethCopy);
            if (rxWakeCallback != null) {
                rxWakeCallback.run();
            }
            return;
        }

        OcModemBridge bridge = this.modemBridge;
        if (bridge != null) {
            bridge.onOcPacketReceived(pkt.source(), pkt.port(), distance, data);
            if (rxWakeCallback != null) {
                rxWakeCallback.run();
            }
        }
    }

    private static boolean isVirtualLanEthPayload(Object[] data) {
        return data != null && data.length >= 3
            && ETH_MAGIC.equals(data[0])
            && data[1] instanceof Number
            && data[2] instanceof byte[];
    }

    // -------------------------------------------------------------------------
    // MAC Learning, Peer Registry (.oc Local DNS), and Ring Deduplication
    // -------------------------------------------------------------------------

    private void learnPeerFromInboundEth(String sourceOcAddr, byte[] ethFrame) {
        if (sourceOcAddr == null || sourceOcAddr.isEmpty() || ethFrame.length < NetPacketUtil.ETH_HEADER_LEN) {
            return;
        }
        long now = System.currentTimeMillis();
        byte[] srcMac = null;
        long srcMacKey = -1L;
        if ((ethFrame[6] & 1) == 0) {
            srcMac = Arrays.copyOfRange(ethFrame, 6, 12);
            srcMacKey = macToLong(ethFrame, 6);
        }
        int learnedIp = extractLanSourceIpv4(ethFrame);

        synchronized (stateLock) {
            if (srcMacKey >= 0L) {
                macTable.put(Long.valueOf(srcMacKey), new LearnedMac(sourceOcAddr, now));
            }
            LearnedPeer existing = peersByAddr.get(sourceOcAddr);
            if (existing == null) {
                peersByAddr.put(sourceOcAddr, new LearnedPeer(sourceOcAddr, learnedIp, srcMac, now));
            } else {
                existing.lastSeenMs = now;
                if (learnedIp != 0) {
                    existing.ipv4 = learnedIp;
                }
                if (srcMac != null) {
                    existing.mac = srcMac;
                }
            }
        }
    }

    /** Manually registers or updates a peer VM entry (also useful for discovery & unit tests). */
    public void recordDiscoveredPeer(String peerOcAddr, int peerIpv4, byte[] peerMac) {
        if (peerOcAddr == null || peerOcAddr.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        byte[] macCopy = (peerMac != null && peerMac.length == 6) ? Arrays.copyOf(peerMac, 6) : null;
        synchronized (stateLock) {
            if (macCopy != null && (macCopy[0] & 1) == 0) {
                macTable.put(Long.valueOf(macToLong(macCopy, 0)), new LearnedMac(peerOcAddr, now));
            }
            peersByAddr.put(peerOcAddr, new LearnedPeer(peerOcAddr, peerIpv4, macCopy, now));
        }
    }

    /**
     * Resolves a {@code <short-uuid>} or full OC network UUID label (from {@code <label>.oc}) to a
     * discovered peer VM's IPv4 address, or {@code 0} if unknown.
     */
    public int resolvePeerIp(String uuidLabel) {
        if (uuidLabel == null || uuidLabel.isEmpty()) {
            return 0;
        }
        String needle = uuidLabel.trim()
            .toLowerCase(Locale.ROOT);
        if (needle.length() < 4) {
            return 0;
        }
        synchronized (stateLock) {
            for (LearnedPeer peer : peersByAddr.values()) {
                if (peer.ipv4 == 0 || peer.ocAddr == null) {
                    continue;
                }
                String lower = peer.ocAddr.toLowerCase(Locale.ROOT);
                if (lower.equals(needle) || lower.startsWith(needle)) {
                    return peer.ipv4;
                }
            }
        }
        return 0;
    }

    @Override
    public List<OcModemBridge.PeerInfo> getDiscoveredPeers() {
        List<OcModemBridge.PeerInfo> list = new ArrayList<OcModemBridge.PeerInfo>();
        synchronized (stateLock) {
            for (LearnedPeer p : peersByAddr.values()) {
                list.add(new OcModemBridge.PeerInfo(p.ocAddr, p.ipv4, p.mac));
            }
        }
        return list;
    }

    public String lookupMacTarget(byte[] mac) {
        if (mac == null || mac.length < 6) {
            return null;
        }
        return lookupMacTarget(macToLong(mac, 0));
    }

    private String lookupMacTarget(long macKey) {
        long now = System.currentTimeMillis();
        synchronized (stateLock) {
            LearnedMac entry = macTable.get(Long.valueOf(macKey));
            if (entry == null) {
                return null;
            }
            if (now - entry.lastSeenMs >= MAC_TABLE_TTL_MS) {
                macTable.remove(Long.valueOf(macKey));
                return null;
            }
            return entry.ocAddr;
        }
    }

    public void pruneExpiredMacEntries(long nowMs) {
        synchronized (stateLock) {
            Iterator<Map.Entry<Long, LearnedMac>> it = macTable.entrySet()
                .iterator();
            while (it.hasNext()) {
                if (nowMs - it.next()
                    .getValue().lastSeenMs >= MAC_TABLE_TTL_MS) {
                    it.remove();
                }
            }
        }
    }

    private boolean markDedupIfUnseen(String sourceAddr, int frameId) {
        DedupKey key = new DedupKey(sourceAddr, frameId);
        synchronized (stateLock) {
            if (dedupCache.containsKey(key)) {
                return false;
            }
            dedupCache.put(key, Boolean.TRUE);
            return true;
        }
    }

    private void recordDedupSeen(String sourceAddr, int frameId) {
        synchronized (stateLock) {
            dedupCache.put(new DedupKey(sourceAddr, frameId), Boolean.TRUE);
        }
    }

    private static int extractLanSourceIpv4(byte[] ethFrame) {
        int etherType = NetPacketUtil.getU16(ethFrame, 12);
        int candidate = 0;
        if (etherType == NetPacketUtil.ETH_TYPE_ARP && ethFrame.length >= NetPacketUtil.ETH_HEADER_LEN + 28) {
            candidate = NetPacketUtil.getU32(ethFrame, NetPacketUtil.ETH_HEADER_LEN + 14);
        } else if (etherType == NetPacketUtil.ETH_TYPE_IPV4
            && ethFrame.length >= NetPacketUtil.ETH_HEADER_LEN + NetPacketUtil.IPV4_MIN_HEADER_LEN) {
                candidate = NetPacketUtil.getU32(ethFrame, NetPacketUtil.ETH_HEADER_LEN + 12);
            }
        if (((candidate >>> 24) & 0xFF) == 10 && candidate != UserModeNetStack.GATEWAY_IP
            && candidate != OcModemBridge.BRIDGE_IP) {
            return candidate;
        }
        return 0;
    }

    public static long macToLong(byte[] buf, int off) {
        return ((long) (buf[off] & 0xFF) << 40) | ((long) (buf[off + 1] & 0xFF) << 32)
            | ((long) (buf[off + 2] & 0xFF) << 24)
            | ((long) (buf[off + 3] & 0xFF) << 16)
            | ((long) (buf[off + 4] & 0xFF) << 8)
            | (buf[off + 5] & 0xFFL);
    }
}
