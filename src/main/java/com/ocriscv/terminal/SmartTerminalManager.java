package com.ocriscv.terminal;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.item.ItemStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.ChatComponentTranslation;
import net.minecraft.world.World;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.display.IScreenT4Host;
import com.ocriscv.display.PacketScreenT4Control;
import com.ocriscv.display.PacketScreenT4Input;
import com.ocriscv.display.PacketScreenT4StreamAck;
import com.ocriscv.display.PacketScreenT4StreamChunk;
import com.ocriscv.display.ScreenT4Buffer;
import com.ocriscv.display.ScreenT4ClientStream;
import com.ocriscv.display.ScreenT4DirectSwapchain;
import com.ocriscv.display.TileEntityScreenT4;
import com.ocriscv.display.VmInputCaptureController;

/**
 * Authoritative server-side manager for mounted {@link SmartTerminalServer}s and active handheld
 * {@link ItemSmartTerminal} sessions.
 *
 * <p>
 * Responsibilities:
 * <ul>
 * <li>Tracks all live Rack-mounted {@link SmartTerminalServer}s by {@code serverUuid} (cleared on
 * {@code FMLServerAboutToStartEvent} and {@code FMLServerStoppedEvent}).</li>
 * <li>Validates binding keys, target liveness, dimension match, and wireless range both on open
 * ({@link #tryOpenSession}) and on every server tick ({@link #tickServer}).</li>
 * <li>Pumps per-session Stream V3 / H.264 Stream V4 frames via {@link ScreenT4ClientStream} (or
 * lightweight state heartbeats when same-JVM singleplayer {@link ScreenT4DirectSwapchain} is
 * active).</li>
 * <li>Routes validated input, control ({@code Close}, {@code Mode}, {@code Resolution},
 * {@code Sync}, {@code Ctrl+Alt+Del}), clipboard paste, and stream ACKs strictly on the Minecraft
 * server tick thread.</li>
 * </ul>
 *
 * <p>
 * Strictly dedicated-server safe (zero {@code net.minecraft.client.*} or {@code org.lwjgl.*}
 * references).
 */
public final class SmartTerminalManager {

    private static final int HEARTBEAT_INTERVAL_TICKS = 20;

    /** Package-private packet capture hook for headless unit tests (always null in production). */
    interface TestPacketSink {

        void onOpenPacket(UUID playerUuid, PacketSmartTerminalOpen pkt);

        void onFramePacket(UUID playerUuid, PacketSmartTerminalFrame pkt);
    }

    /** Package-private chat capture hook for headless unit tests (always null in production). */
    interface TestChatSink {

        void onChat(UUID playerUuid, ChatComponentTranslation msg);
    }

    /** Authoritative live remote T4 session owned by a single player. */
    public static final class ActiveSession {

        public final int sessionId;
        public final UUID playerUuid;
        public final byte bindMode;
        public final UUID targetUuid;
        public final String bindingKey;
        public volatile int boundDim;
        public volatile int boundX;
        public volatile int boundY;
        public volatile int boundZ;
        public volatile int maxRange;
        public final boolean localDirectEligible;
        public final ScreenT4ClientStream stream;

        volatile WeakReference<EntityPlayerMP> playerRef;
        volatile WeakReference<TileEntityScreenT4> trackedPhysicalHost;
        volatile boolean trackedAsRemoteOnPhysical;
        volatile boolean lastLocalDirectActive;
        volatile int lastSentWidth = -1;
        volatile int lastSentHeight = -1;
        volatile int lastSentDisplayMode = -1;
        volatile boolean lastSentVmActive;
        volatile boolean lastSentPixelMode;
        volatile int heartbeatCountdown;

        ActiveSession(int sessionId, EntityPlayerMP player, byte bindMode, UUID targetUuid, String bindingKey,
            int boundDim, int boundX, int boundY, int boundZ, int maxRange, boolean localDirectEligible,
            long nowNanos) {
            this.sessionId = sessionId;
            this.playerUuid = player.getUniqueID();
            this.playerRef = new WeakReference<EntityPlayerMP>(player);
            this.bindMode = bindMode;
            this.targetUuid = targetUuid;
            this.bindingKey = (bindingKey != null) ? bindingKey : "";
            this.boundDim = boundDim;
            this.boundX = boundX;
            this.boundY = boundY;
            this.boundZ = boundZ;
            this.maxRange = maxRange;
            this.localDirectEligible = localDirectEligible;
            this.stream = new ScreenT4ClientStream(this.playerUuid, 1, nowNanos);
            this.stream.setGuiOpen(true);
        }

        void closeAndRelease() {
            stream.closeAndRelease();
            detachPhysicalViewerTracking();
        }

        void attachPhysicalViewerTracking(TileEntityScreenT4 origin, boolean remoteViewer) {
            TileEntityScreenT4 prev = (trackedPhysicalHost != null) ? trackedPhysicalHost.get() : null;
            if (prev != null && prev != origin && trackedAsRemoteOnPhysical) {
                prev.removeRemoteTerminalViewer(playerUuid);
                trackedAsRemoteOnPhysical = false;
            }
            trackedPhysicalHost = (origin != null) ? new WeakReference<TileEntityScreenT4>(origin) : null;
            if (origin != null && remoteViewer) {
                origin.addRemoteTerminalViewer(playerUuid);
                trackedAsRemoteOnPhysical = true;
            } else if (origin != null && trackedAsRemoteOnPhysical) {
                origin.removeRemoteTerminalViewer(playerUuid);
                trackedAsRemoteOnPhysical = false;
            }
        }

        void detachPhysicalViewerTracking() {
            TileEntityScreenT4 prev = (trackedPhysicalHost != null) ? trackedPhysicalHost.get() : null;
            if (prev != null && trackedAsRemoteOnPhysical) {
                prev.removeRemoteTerminalViewer(playerUuid);
            }
            trackedPhysicalHost = null;
            trackedAsRemoteOnPhysical = false;
        }
    }

    private static final class ResolvedTarget {

        final IScreenT4Host host;
        final String failLangKey;
        final Object[] failLangArgs;
        final double distSq;
        final int effectiveMaxRange;

        ResolvedTarget(IScreenT4Host host, double distSq, int effectiveMaxRange) {
            this.host = host;
            this.failLangKey = null;
            this.failLangArgs = null;
            this.distSq = distSq;
            this.effectiveMaxRange = effectiveMaxRange;
        }

        ResolvedTarget(String failLangKey, Object... failLangArgs) {
            this.host = null;
            this.failLangKey = failLangKey;
            this.failLangArgs = failLangArgs;
            this.distSq = Double.MAX_VALUE;
            this.effectiveMaxRange = 0;
        }
    }

    private static final ConcurrentHashMap<UUID, SmartTerminalServer> SERVERS = new ConcurrentHashMap<UUID, SmartTerminalServer>();
    private static final ConcurrentHashMap<UUID, ActiveSession> SESSIONS = new ConcurrentHashMap<UUID, ActiveSession>();
    private static final AtomicInteger NEXT_SESSION_ID = new AtomicInteger(1);

    private static long serverTickCounter;
    private static long[] dirtyDrainScratch;

    private static volatile TestPacketSink testPacketSink;
    private static volatile TestChatSink testChatSink;
    private static volatile Boolean integratedSingleplayerOverrideForTest;

    private SmartTerminalManager() {}

    // -------------------------------------------------------------------------
    // Test Hooks
    // -------------------------------------------------------------------------

    static void setTestPacketSink(TestPacketSink sink) {
        testPacketSink = sink;
    }

    static void setTestChatSink(TestChatSink sink) {
        testChatSink = sink;
    }

    static void setIntegratedSingleplayerOverrideForTest(Boolean override) {
        integratedSingleplayerOverrideForTest = override;
    }

    static Boolean getIntegratedSingleplayerOverrideForTest() {
        return integratedSingleplayerOverrideForTest;
    }

    // -------------------------------------------------------------------------
    // Server Registry Lifecycle
    // -------------------------------------------------------------------------

    public static void registerServer(SmartTerminalServer server) {
        if (server == null || server.getServerUuid() == null || server.isRemote() || server.isHostInvalidOrUnloaded()) {
            return;
        }
        SERVERS.put(server.getServerUuid(), server);
    }

    public static void unregisterServer(SmartTerminalServer server) {
        if (server == null || server.getServerUuid() == null) {
            return;
        }
        UUID id = server.getServerUuid();
        SERVERS.remove(id, server);
        closeSessionsForServer(id, null, "chat.ocriscv.smart_terminal.offline");
    }

    public static SmartTerminalServer getServer(UUID serverUuid) {
        return (serverUuid != null) ? SERVERS.get(serverUuid) : null;
    }

    public static int getRegisteredServerCount() {
        return SERVERS.size();
    }

    public static int getActiveSessionCount() {
        return SESSIONS.size();
    }

    public static ActiveSession getSessionForPlayer(UUID playerUuid) {
        return (playerUuid != null) ? SESSIONS.get(playerUuid) : null;
    }

    public static void onBindingKeyEvicted(UUID serverUuid, String evictedKey) {
        if (serverUuid == null || evictedKey == null || evictedKey.isEmpty()) {
            return;
        }
        closeSessionsForServer(serverUuid, evictedKey, "chat.ocriscv.smart_terminal.offline");
    }

    public static boolean hasActiveSessionForServer(UUID serverUuid) {
        if (serverUuid == null || SESSIONS.isEmpty()) {
            return false;
        }
        for (ActiveSession s : SESSIONS.values()) {
            if (s.bindMode == ItemSmartTerminal.BIND_MODE_RACK_SERVER && serverUuid.equals(s.targetUuid)) {
                return true;
            }
        }
        return false;
    }

    public static boolean hasRemoteNetworkSessionForServer(UUID serverUuid) {
        if (serverUuid == null || SESSIONS.isEmpty()) {
            return false;
        }
        for (ActiveSession s : SESSIONS.values()) {
            if (s.bindMode == ItemSmartTerminal.BIND_MODE_RACK_SERVER && serverUuid.equals(s.targetUuid)
                && !s.lastLocalDirectActive) {
                return true;
            }
        }
        return false;
    }

    public static int getActiveViewerCountForServer(UUID serverUuid) {
        if (serverUuid == null || SESSIONS.isEmpty()) {
            return 0;
        }
        int count = 0;
        for (ActiveSession s : SESSIONS.values()) {
            if (s.bindMode == ItemSmartTerminal.BIND_MODE_RACK_SERVER && serverUuid.equals(s.targetUuid)) {
                count++;
            }
        }
        return count;
    }

    /**
     * Clears all registered servers, active terminal sessions, and queued server packet tasks
     * (invoked on {@code FMLServerAboutToStartEvent} and {@code FMLServerStoppedEvent}).
     */
    public static void clearAll() {
        for (ActiveSession s : SESSIONS.values()) {
            if (s != null) {
                s.closeAndRelease();
            }
        }
        SESSIONS.clear();
        SERVERS.clear();
        SmartTerminalPackets.clearServerTasks();
        serverTickCounter = 0L;
        dirtyDrainScratch = null;
    }

    // -------------------------------------------------------------------------
    // Opening & Closing Sessions
    // -------------------------------------------------------------------------

    /**
     * Validates a player's held {@link ItemSmartTerminal} and opens a live remote T4 session,
     * sending {@link PacketSmartTerminalOpen} (or a clear localized chat error if unpaired,
     * offline, or out of wireless range).
     */
    public static boolean tryOpenSession(EntityPlayerMP player, ItemStack stack) {
        if (player == null || player.isDead) {
            return false;
        }
        if (!ItemSmartTerminal.isSmartTerminal(stack) || !ItemSmartTerminal.isPaired(stack)) {
            sendChat(player, new ChatComponentTranslation("chat.ocriscv.smart_terminal.unpaired"));
            return false;
        }

        byte bindMode = ItemSmartTerminal.getBindMode(stack);
        UUID targetUuid = ItemSmartTerminal.getTargetUuid(stack);
        String bindingKey = ItemSmartTerminal.getBindingKey(stack);
        int boundDim = ItemSmartTerminal.getBoundDim(stack);
        int boundX = ItemSmartTerminal.getBoundX(stack);
        int boundY = ItemSmartTerminal.getBoundY(stack);
        int boundZ = ItemSmartTerminal.getBoundZ(stack);

        ResolvedTarget resolved = resolveTarget(
            player,
            bindMode,
            targetUuid,
            bindingKey,
            boundDim,
            boundX,
            boundY,
            boundZ);
        if (resolved.host == null) {
            sendChat(player, buildChatMessage(resolved.failLangKey, resolved.failLangArgs));
            return false;
        }

        IScreenT4Host host = resolved.host;
        if (host instanceof TileEntityScreenT4) {
            TileEntityScreenT4 orig = ((TileEntityScreenT4) host).getOrigin();
            boundX = orig.xCoord;
            boundY = orig.yCoord;
            boundZ = orig.zCoord;
            if (orig.getWorldObj() != null && orig.getWorldObj().provider != null) {
                boundDim = orig.getWorldObj().provider.dimensionId;
            }
        } else if (host instanceof SmartTerminalServer) {
            SmartTerminalServer srv = (SmartTerminalServer) host;
            boundDim = srv.getDimId();
            boundX = (int) Math.floor(srv.xPosition());
            boundY = (int) Math.floor(srv.yPosition());
            boundZ = (int) Math.floor(srv.zPosition());
        }

        // Cleanly close any prior open Smart Terminal session for this player.
        closeSessionForPlayer(player.getUniqueID(), player, false, null, null);

        int sid = allocateSessionId();
        boolean localDirectEligible = isIntegratedServerSingleplayer()
            && !OcRiscVConfig.screenT4ForceNetworkCodecInSingleplayer
            && isLocalSameJvmPlayer(player);
        ScreenT4Buffer buf = host.getBuffer();
        int width = buf.getWidth();
        int height = buf.getHeight();
        int displayMode = buf.getDisplayMode();
        boolean vmActive = host.isClientVmActive();
        boolean pixelMode = host.isClientPixelModeActive();
        boolean directNow = localDirectEligible && host.isDirectSwapchainActive();

        ActiveSession session = new ActiveSession(
            sid,
            player,
            bindMode,
            targetUuid,
            bindingKey,
            boundDim,
            boundX,
            boundY,
            boundZ,
            resolved.effectiveMaxRange,
            localDirectEligible,
            System.nanoTime());
        session.lastLocalDirectActive = directNow;
        session.lastSentWidth = width;
        session.lastSentHeight = height;
        session.lastSentDisplayMode = displayMode;
        session.lastSentVmActive = vmActive;
        session.lastSentPixelMode = pixelMode;
        session.heartbeatCountdown = HEARTBEAT_INTERVAL_TICKS;

        if (host instanceof TileEntityScreenT4) {
            session.attachPhysicalViewerTracking((TileEntityScreenT4) host, !directNow);
        }

        SESSIONS.put(player.getUniqueID(), session);

        if (host instanceof SmartTerminalServer) {
            SmartTerminalServer srv = (SmartTerminalServer) host;
            srv.setRemoteNetworkViewersPresent(hasRemoteNetworkSessionForServer(srv.getServerUuid()));
            srv.notifyRackSlotChanged();
        }

        String title = host.getDisplayHostTitle();
        PacketSmartTerminalOpen openPkt = new PacketSmartTerminalOpen(
            sid,
            targetUuid,
            bindMode,
            boundDim,
            boundX,
            boundY,
            boundZ,
            width,
            height,
            displayMode,
            resolved.effectiveMaxRange,
            true,
            localDirectEligible,
            vmActive,
            pixelMode,
            title,
            "");
        sendOpenPacket(player, openPkt);
        return true;
    }

    private static int allocateSessionId() {
        while (true) {
            int cur = NEXT_SESSION_ID.get();
            int next = (cur == Integer.MAX_VALUE || cur <= 0) ? 1 : (cur + 1);
            if (NEXT_SESSION_ID.compareAndSet(cur, next)) {
                return cur > 0 ? cur : 1;
            }
        }
    }

    private static void closeSessionsForServer(UUID serverUuid, String onlyMatchingKey, String reasonKey) {
        if (serverUuid == null || SESSIONS.isEmpty()) {
            return;
        }
        List<ActiveSession> toClose = null;
        for (ActiveSession s : SESSIONS.values()) {
            if (s.bindMode == ItemSmartTerminal.BIND_MODE_RACK_SERVER && serverUuid.equals(s.targetUuid)) {
                if (onlyMatchingKey == null || onlyMatchingKey.equals(s.bindingKey)) {
                    if (toClose == null) {
                        toClose = new ArrayList<ActiveSession>(2);
                    }
                    toClose.add(s);
                }
            }
        }
        if (toClose != null) {
            for (int i = 0; i < toClose.size(); i++) {
                ActiveSession s = toClose.get(i);
                EntityPlayerMP player = resolveLivePlayer(s);
                closeSessionForPlayer(s.playerUuid, player, true, reasonKey, null);
            }
        }
    }

    private static void closeSessionForPlayer(UUID playerUuid, EntityPlayerMP player, boolean sendClosePacket,
        String reasonKey, Object[] reasonArgs) {
        if (playerUuid == null) {
            return;
        }
        ActiveSession removed = SESSIONS.remove(playerUuid);
        if (removed == null) {
            return;
        }
        // Release any held VM inputs on the target host cleanly before closing.
        IScreenT4Host host = resolveHostIgnoringRange(removed, player);
        if (host != null && !host.isHostInvalidOrUnloaded()) {
            host.handleRemoteTerminalInput(player, PacketScreenT4Input.TYPE_GUI_CLOSE, 0, 0, '\0', (byte) 0);
        }
        removed.closeAndRelease();

        if (removed.bindMode == ItemSmartTerminal.BIND_MODE_RACK_SERVER) {
            SmartTerminalServer srv = SERVERS.get(removed.targetUuid);
            if (srv != null) {
                srv.setRemoteNetworkViewersPresent(hasRemoteNetworkSessionForServer(srv.getServerUuid()));
                srv.notifyRackSlotChanged();
            }
        }
        if (sendClosePacket && player != null) {
            sendOpenPacket(player, PacketSmartTerminalOpen.close(removed.sessionId, removed.targetUuid, reasonKey));
            if (reasonKey != null && !reasonKey.isEmpty()) {
                sendChat(player, buildChatMessage(reasonKey, reasonArgs));
            }
        }
    }

    // -------------------------------------------------------------------------
    // Server Tick: Range & Binding Enforcement + Stream Pumping
    // -------------------------------------------------------------------------

    /**
     * Ticks all active Smart Terminal sessions strictly on the Minecraft server thread (called
     * from {@code OcRiscVMod.ConsoleTickHandler} on {@code Phase.END}): enforces live target,
     * binding key validity, dimension, and wireless range every tick, and pumps Stream V3 / H.264
     * chunks or singleplayer direct state heartbeats.
     */
    public static void tickServer() {
        SmartTerminalPackets.drainServerTasks();
        serverTickCounter++;
        if (SESSIONS.isEmpty()) {
            return;
        }

        long nowNanos = System.nanoTime();
        List<ActiveSession> snapshot = new ArrayList<ActiveSession>(SESSIONS.values());
        Map<ScreenT4Buffer, List<SessionPumpEntry>> networkedByBuffer = null;

        for (int i = 0; i < snapshot.size(); i++) {
            ActiveSession session = snapshot.get(i);
            if (SESSIONS.get(session.playerUuid) != session) {
                continue;
            }
            EntityPlayerMP player = resolveLivePlayer(session);
            if (player == null || player.isDead) {
                closeSessionForPlayer(session.playerUuid, player, false, null, null);
                continue;
            }

            ResolvedTarget resolved = resolveTarget(
                player,
                session.bindMode,
                session.targetUuid,
                session.bindingKey,
                session.boundDim,
                session.boundX,
                session.boundY,
                session.boundZ);
            if (resolved.host == null) {
                closeSessionForPlayer(
                    session.playerUuid,
                    player,
                    true,
                    resolved.failLangKey,
                    resolved.failLangArgs);
                continue;
            }

            IScreenT4Host host = resolved.host;
            session.maxRange = resolved.effectiveMaxRange;
            boolean originShifted = false;
            if (host instanceof TileEntityScreenT4) {
                TileEntityScreenT4 orig = ((TileEntityScreenT4) host).getOrigin();
                if (session.boundX != orig.xCoord || session.boundY != orig.yCoord || session.boundZ != orig.zCoord) {
                    session.boundX = orig.xCoord;
                    session.boundY = orig.yCoord;
                    session.boundZ = orig.zCoord;
                    originShifted = true;
                }
            }

            ScreenT4Buffer buf = host.getBuffer();
            int curW = buf.getWidth();
            int curH = buf.getHeight();
            int curMode = buf.getDisplayMode();
            boolean vmActive = host.isClientVmActive();
            boolean pixelMode = host.isClientPixelModeActive();

            if (originShifted) {
                sendOpenPacket(
                    player,
                    new PacketSmartTerminalOpen(
                        session.sessionId,
                        session.targetUuid,
                        session.bindMode,
                        session.boundDim,
                        session.boundX,
                        session.boundY,
                        session.boundZ,
                        curW,
                        curH,
                        curMode,
                        session.maxRange,
                        true,
                        session.localDirectEligible,
                        vmActive,
                        pixelMode,
                        host.getDisplayHostTitle(),
                        ""));
            }

            boolean directAllowed = session.localDirectEligible && !OcRiscVConfig.screenT4ForceNetworkCodecInSingleplayer;
            ScreenT4DirectSwapchain directSwap = directAllowed ? host.getDirectSwapchain() : null;
            boolean directActive = directAllowed && directSwap != null && directSwap.isActive();

            if (host instanceof TileEntityScreenT4) {
                session.attachPhysicalViewerTracking((TileEntityScreenT4) host, !directActive);
            } else if (host instanceof SmartTerminalServer) {
                SmartTerminalServer srv = (SmartTerminalServer) host;
                srv.setRemoteNetworkViewersPresent(hasRemoteNetworkSessionForServer(srv.getServerUuid()));
            }

            boolean wasDirect = session.lastLocalDirectActive;
            session.lastLocalDirectActive = directActive;
            if (wasDirect && !directActive) {
                // Transitioned from singleplayer direct swapchain back to networked stream -> force keyframe.
                int nextEp = session.stream.getStreamEpoch() + 1;
                session.stream.bumpEpochForKeyframe(nextEp, buf.getResolutionGeneration(), curW, curH, nowNanos);
            }

            if (directActive) {
                boolean stateChanged = (curW != session.lastSentWidth || curH != session.lastSentHeight
                    || curMode != session.lastSentDisplayMode
                    || vmActive != session.lastSentVmActive
                    || pixelMode != session.lastSentPixelMode
                    || !wasDirect);
                session.heartbeatCountdown--;
                if (stateChanged || session.heartbeatCountdown <= 0) {
                    session.lastSentWidth = curW;
                    session.lastSentHeight = curH;
                    session.lastSentDisplayMode = curMode;
                    session.lastSentVmActive = vmActive;
                    session.lastSentPixelMode = pixelMode;
                    session.heartbeatCountdown = HEARTBEAT_INTERVAL_TICKS;
                    sendFramePacket(
                        player,
                        PacketSmartTerminalFrame.heartbeat(
                            session.sessionId,
                            curW,
                            curH,
                            true,
                            vmActive,
                            pixelMode,
                            curMode));
                }
            } else {
                if (networkedByBuffer == null) {
                    networkedByBuffer = new IdentityHashMap<ScreenT4Buffer, List<SessionPumpEntry>>();
                }
                List<SessionPumpEntry> list = networkedByBuffer.get(buf);
                if (list == null) {
                    list = new ArrayList<SessionPumpEntry>(2);
                    networkedByBuffer.put(buf, list);
                }
                list.add(
                    new SessionPumpEntry(
                        session,
                        player,
                        host,
                        resolved.distSq,
                        curW,
                        curH,
                        curMode,
                        vmActive,
                        pixelMode));
            }
        }

        if (networkedByBuffer == null || networkedByBuffer.isEmpty()) {
            return;
        }

        for (Map.Entry<ScreenT4Buffer, List<SessionPumpEntry>> entry : networkedByBuffer.entrySet()) {
            ScreenT4Buffer buf = entry.getKey();
            List<SessionPumpEntry> entries = entry.getValue();
            long[] newlyDirty = buf.drainTerminalDirtyBits(dirtyDrainScratch);
            if (newlyDirty != null) {
                dirtyDrainScratch = newlyDirty;
            }
            for (int i = 0; i < entries.size(); i++) {
                SessionPumpEntry item = entries.get(i);
                ActiveSession session = item.session;
                ScreenT4ClientStream stream = session.stream;
                if (newlyDirty != null) {
                    stream.accumulateDirtyBits(newlyDirty);
                }
                boolean turbo = item.host.isTurboStreamingEnabled();
                int maxChunks = stream.getMaxChunksPerTick(turbo, item.distSq);
                stream.checkStaleAckTimeout(nowNanos);
                boolean scheduled = stream
                    .tryScheduleEncode(buf, 0, 0, 0, serverTickCounter, nowNanos, item.distSq, turbo);
                byte hostStateFlags = PacketSmartTerminalFrame
                    .packHostStateFlags(false, item.vmActive, item.pixelMode, false, item.displayMode);

                int sentChunks = 0;
                for (int c = 0; c < maxChunks; c++) {
                    PacketScreenT4StreamChunk chunk = stream.pollReadyChunk(nowNanos);
                    if (chunk == null) {
                        break;
                    }
                    PacketSmartTerminalFrame framePkt = new PacketSmartTerminalFrame(
                        session.sessionId,
                        chunk.getStreamEpoch(),
                        chunk.getFrameSeq(),
                        chunk.getWidth(),
                        chunk.getHeight(),
                        chunk.getChunkIdx(),
                        chunk.getChunkCount(),
                        chunk.getFlags(),
                        hostStateFlags,
                        chunk.getPayload());
                    sendFramePacket(item.player, framePkt);
                    sentChunks++;
                }
                if (!scheduled && sentChunks > 0) {
                    stream.tryScheduleEncode(buf, 0, 0, 0, serverTickCounter, nowNanos, item.distSq, turbo);
                }

                boolean stateChanged = (item.width != session.lastSentWidth || item.height != session.lastSentHeight
                    || item.displayMode != session.lastSentDisplayMode
                    || item.vmActive != session.lastSentVmActive
                    || item.pixelMode != session.lastSentPixelMode);
                if (sentChunks > 0) {
                    session.lastSentWidth = item.width;
                    session.lastSentHeight = item.height;
                    session.lastSentDisplayMode = item.displayMode;
                    session.lastSentVmActive = item.vmActive;
                    session.lastSentPixelMode = item.pixelMode;
                    session.heartbeatCountdown = HEARTBEAT_INTERVAL_TICKS;
                } else if (stateChanged) {
                    session.lastSentWidth = item.width;
                    session.lastSentHeight = item.height;
                    session.lastSentDisplayMode = item.displayMode;
                    session.lastSentVmActive = item.vmActive;
                    session.lastSentPixelMode = item.pixelMode;
                    session.heartbeatCountdown = HEARTBEAT_INTERVAL_TICKS;
                    sendFramePacket(
                        item.player,
                        PacketSmartTerminalFrame.heartbeat(
                            session.sessionId,
                            item.width,
                            item.height,
                            false,
                            item.vmActive,
                            item.pixelMode,
                            item.displayMode));
                }
            }
        }
    }

    private static final class SessionPumpEntry {

        final ActiveSession session;
        final EntityPlayerMP player;
        final IScreenT4Host host;
        final double distSq;
        final int width;
        final int height;
        final int displayMode;
        final boolean vmActive;
        final boolean pixelMode;

        SessionPumpEntry(ActiveSession session, EntityPlayerMP player, IScreenT4Host host, double distSq, int width,
            int height, int displayMode, boolean vmActive, boolean pixelMode) {
            this.session = session;
            this.player = player;
            this.host = host;
            this.distSq = distSq;
            this.width = width;
            this.height = height;
            this.displayMode = displayMode;
            this.vmActive = vmActive;
            this.pixelMode = pixelMode;
        }
    }

    // -------------------------------------------------------------------------
    // Server-Thread Inbound Packet Handlers
    // -------------------------------------------------------------------------

    static void handleInput(EntityPlayerMP player, int sessionId, byte eventType, int arg0, int arg1, char typedChar,
        byte modifiers) {
        if (player == null) {
            return;
        }
        ActiveSession session = SESSIONS.get(player.getUniqueID());
        if (session == null || session.sessionId != sessionId) {
            return;
        }
        if (eventType == PacketScreenT4Input.TYPE_GUI_CLOSE) {
            closeSessionForPlayer(player.getUniqueID(), player, false, null, null);
            return;
        }
        if (eventType == PacketScreenT4Input.TYPE_RELEASE_ALL) {
            IScreenT4Host host = resolveHostIgnoringRange(session, player);
            if (host != null && !host.isHostInvalidOrUnloaded()) {
                host.handleRemoteTerminalInput(player, eventType, arg0, arg1, typedChar, modifiers);
            }
            return;
        }
        ResolvedTarget resolved = resolveTarget(
            player,
            session.bindMode,
            session.targetUuid,
            session.bindingKey,
            session.boundDim,
            session.boundX,
            session.boundY,
            session.boundZ);
        if (resolved.host == null) {
            closeSessionForPlayer(player.getUniqueID(), player, true, resolved.failLangKey, resolved.failLangArgs);
            return;
        }
        resolved.host.handleRemoteTerminalInput(player, eventType, arg0, arg1, typedChar, modifiers);
    }

    static void handleControl(EntityPlayerMP player, int sessionId, byte action, int arg0, int arg1) {
        if (player == null) {
            return;
        }
        ActiveSession session = SESSIONS.get(player.getUniqueID());
        if (session == null || session.sessionId != sessionId) {
            return;
        }
        if (action == PacketSmartTerminalControl.ACTION_CLOSE) {
            closeSessionForPlayer(player.getUniqueID(), player, false, null, null);
            return;
        }
        ResolvedTarget resolved = resolveTarget(
            player,
            session.bindMode,
            session.targetUuid,
            session.bindingKey,
            session.boundDim,
            session.boundX,
            session.boundY,
            session.boundZ);
        if (resolved.host == null) {
            closeSessionForPlayer(player.getUniqueID(), player, true, resolved.failLangKey, resolved.failLangArgs);
            return;
        }
        IScreenT4Host host = resolved.host;
        if (action == PacketSmartTerminalControl.ACTION_SET_MODE) {
            host.handleRemoteTerminalControl(player, PacketScreenT4Control.ACTION_SET_MODE, arg0, 0);
            session.lastSentDisplayMode = -1;
        } else if (action == PacketSmartTerminalControl.ACTION_SET_RESOLUTION) {
            host.handleRemoteTerminalControl(player, PacketScreenT4Control.ACTION_SET_RESOLUTION, arg0, arg1);
            session.lastSentWidth = -1;
        } else if (action == PacketSmartTerminalControl.ACTION_SYNC_REQUEST) {
            ScreenT4Buffer buf = host.getBuffer();
            int nextEp = session.stream.getStreamEpoch() + 1;
            session.stream.bumpEpochForKeyframe(
                nextEp,
                buf.getResolutionGeneration(),
                buf.getWidth(),
                buf.getHeight(),
                System.nanoTime());
        } else if (action == PacketSmartTerminalControl.ACTION_CTRL_ALT_DEL) {
            byte ctrl = (byte) PacketScreenT4Input.MOD_CTRL;
            byte ctrlAlt = (byte) (PacketScreenT4Input.MOD_CTRL | PacketScreenT4Input.MOD_ALT);
            host.handleRemoteTerminalInput(player, PacketScreenT4Input.TYPE_RELEASE_ALL, 0, 0, '\0', (byte) 0);
            host.handleRemoteTerminalInput(
                player,
                PacketScreenT4Input.TYPE_KEY_DOWN,
                VmInputCaptureController.KEY_LCONTROL,
                0,
                '\0',
                ctrl);
            host.handleRemoteTerminalInput(
                player,
                PacketScreenT4Input.TYPE_KEY_DOWN,
                VmInputCaptureController.KEY_LMENU,
                0,
                '\0',
                ctrlAlt);
            host.handleRemoteTerminalInput(
                player,
                PacketScreenT4Input.TYPE_KEY_DOWN,
                VmInputCaptureController.KEY_DELETE,
                0,
                '\0',
                ctrlAlt);
            host.handleRemoteTerminalInput(
                player,
                PacketScreenT4Input.TYPE_KEY_UP,
                VmInputCaptureController.KEY_DELETE,
                0,
                '\0',
                ctrlAlt);
            host.handleRemoteTerminalInput(
                player,
                PacketScreenT4Input.TYPE_KEY_UP,
                VmInputCaptureController.KEY_LMENU,
                0,
                '\0',
                ctrl);
            host.handleRemoteTerminalInput(
                player,
                PacketScreenT4Input.TYPE_KEY_UP,
                VmInputCaptureController.KEY_LCONTROL,
                0,
                '\0',
                (byte) 0);
        }
    }

    static void handleClipboard(EntityPlayerMP player, int sessionId, String text, boolean start, boolean end) {
        if (player == null || text == null || text.isEmpty()) {
            return;
        }
        ActiveSession session = SESSIONS.get(player.getUniqueID());
        if (session == null || session.sessionId != sessionId) {
            return;
        }
        ResolvedTarget resolved = resolveTarget(
            player,
            session.bindMode,
            session.targetUuid,
            session.bindingKey,
            session.boundDim,
            session.boundX,
            session.boundY,
            session.boundZ);
        if (resolved.host == null) {
            closeSessionForPlayer(player.getUniqueID(), player, true, resolved.failLangKey, resolved.failLangArgs);
            return;
        }
        resolved.host.handleRemoteTerminalClipboard(player, text, start, end);
    }

    static void handleAck(EntityPlayerMP player, int sessionId, int streamEpoch, int lastAppliedSeq, byte flags,
        int recvWindowBytes) {
        if (player == null) {
            return;
        }
        ActiveSession session = SESSIONS.get(player.getUniqueID());
        if (session == null || session.sessionId != sessionId) {
            return;
        }
        byte effectiveFlags = (byte) (flags | PacketScreenT4StreamAck.FLAG_GUI_OPEN);
        int nextSeed = session.stream.getStreamEpoch() + 1;
        session.stream.onAck(streamEpoch, lastAppliedSeq, effectiveFlags, recvWindowBytes, nextSeed, System.nanoTime());
    }

    // -------------------------------------------------------------------------
    // Target Resolution & Wireless Range Validation
    // -------------------------------------------------------------------------

    private static ResolvedTarget resolveTarget(EntityPlayerMP player, byte bindMode, UUID targetUuid,
        String bindingKey, int boundDim, int boundX, int boundY, int boundZ) {
        if (player == null || targetUuid == null) {
            return new ResolvedTarget("chat.ocriscv.smart_terminal.unpaired");
        }
        int playerDim = getPlayerDim(player);

        if (bindMode == ItemSmartTerminal.BIND_MODE_RACK_SERVER) {
            SmartTerminalServer srv = SERVERS.get(targetUuid);
            if (srv == null || srv.isHostInvalidOrUnloaded() || !srv.isValidBindingKey(bindingKey)) {
                return new ResolvedTarget("chat.ocriscv.smart_terminal.offline");
            }
            int maxRange = Math.max(1, (int) Math.round(srv.getRange()));
            if (!srv.isWithinWirelessRange(playerDim, player.posX, player.posY, player.posZ)) {
                return new ResolvedTarget("chat.ocriscv.smart_terminal.out_of_range", Integer.valueOf(maxRange));
            }
            double distSq = srv.getDistanceSqTo(player.posX, player.posY, player.posZ);
            return new ResolvedTarget(srv, distSq, maxRange);
        }

        if (bindMode == ItemSmartTerminal.BIND_MODE_PHYSICAL_T4) {
            int maxRange = OcRiscVConfig.getSmartTerminalRangeClamped();
            if (playerDim != boundDim) {
                return new ResolvedTarget("chat.ocriscv.smart_terminal.out_of_range", Integer.valueOf(maxRange));
            }
            World world = player.worldObj;
            if (world == null || !world.blockExists(boundX, boundY, boundZ)) {
                return new ResolvedTarget("chat.ocriscv.smart_terminal.offline");
            }
            TileEntity te = world.getTileEntity(boundX, boundY, boundZ);
            if (!(te instanceof TileEntityScreenT4)) {
                return new ResolvedTarget("chat.ocriscv.smart_terminal.offline");
            }
            TileEntityScreenT4 origin = ((TileEntityScreenT4) te).getOrigin();
            if (origin == null || origin.isUnloadedOrInvalid()) {
                return new ResolvedTarget("chat.ocriscv.smart_terminal.offline");
            }
            double distSq = origin.getDistanceSqToMultiBlock(player.posX, player.posY, player.posZ);
            if (distSq > ((double) maxRange * (double) maxRange)) {
                return new ResolvedTarget("chat.ocriscv.smart_terminal.out_of_range", Integer.valueOf(maxRange));
            }
            return new ResolvedTarget(origin, distSq, maxRange);
        }

        return new ResolvedTarget("chat.ocriscv.smart_terminal.unpaired");
    }

    private static IScreenT4Host resolveHostIgnoringRange(ActiveSession session, EntityPlayerMP player) {
        if (session == null) {
            return null;
        }
        if (session.bindMode == ItemSmartTerminal.BIND_MODE_RACK_SERVER) {
            SmartTerminalServer srv = SERVERS.get(session.targetUuid);
            return (srv != null && !srv.isHostInvalidOrUnloaded()) ? srv : null;
        }
        if (session.bindMode == ItemSmartTerminal.BIND_MODE_PHYSICAL_T4) {
            TileEntityScreenT4 tracked = (session.trackedPhysicalHost != null) ? session.trackedPhysicalHost.get()
                : null;
            if (tracked != null && !tracked.isUnloadedOrInvalid()) {
                return tracked.getOrigin();
            }
            if (player != null && player.worldObj != null
                && player.worldObj.blockExists(session.boundX, session.boundY, session.boundZ)) {
                TileEntity te = player.worldObj.getTileEntity(session.boundX, session.boundY, session.boundZ);
                if (te instanceof TileEntityScreenT4) {
                    return ((TileEntityScreenT4) te).getOrigin();
                }
            }
        }
        return null;
    }

    private static int getPlayerDim(EntityPlayerMP player) {
        if (player.worldObj != null && player.worldObj.provider != null) {
            return player.worldObj.provider.dimensionId;
        }
        return player.dimension;
    }

    @SuppressWarnings("unchecked")
    private static EntityPlayerMP resolveLivePlayer(ActiveSession session) {
        if (session == null) {
            return null;
        }
        try {
            MinecraftServer srv = MinecraftServer.getServer();
            if (srv != null && srv.getConfigurationManager() != null
                && srv.getConfigurationManager().playerEntityList != null) {
                List<EntityPlayerMP> list = srv.getConfigurationManager().playerEntityList;
                for (int i = 0; i < list.size(); i++) {
                    EntityPlayerMP mp = list.get(i);
                    if (mp != null && session.playerUuid.equals(mp.getUniqueID())) {
                        session.playerRef = new WeakReference<EntityPlayerMP>(mp);
                        return mp;
                    }
                }
                // Live server is running and player is no longer connected.
                return null;
            }
        } catch (Throwable ignored) {
            // Fall back to direct reference in headless unit tests.
        }
        return (session.playerRef != null) ? session.playerRef.get() : null;
    }

    private static boolean isIntegratedServerSingleplayer() {
        Boolean override = integratedSingleplayerOverrideForTest;
        if (override != null) {
            return override.booleanValue();
        }
        try {
            MinecraftServer srv = MinecraftServer.getServer();
            return srv != null && !srv.isDedicatedServer();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isLocalSameJvmPlayer(EntityPlayerMP player) {
        if (player == null) {
            return false;
        }
        if (integratedSingleplayerOverrideForTest != null && integratedSingleplayerOverrideForTest.booleanValue()) {
            return true;
        }
        if (player.playerNetServerHandler == null || player.playerNetServerHandler.netManager == null) {
            return false;
        }
        return player.playerNetServerHandler.netManager.isLocalChannel();
    }

    private static ChatComponentTranslation buildChatMessage(String key, Object[] args) {
        if (args != null && args.length > 0) {
            return new ChatComponentTranslation(key, args);
        }
        return new ChatComponentTranslation(key);
    }

    private static void sendChat(EntityPlayerMP player, ChatComponentTranslation msg) {
        if (player == null || msg == null) {
            return;
        }
        TestChatSink sink = testChatSink;
        if (sink != null) {
            sink.onChat(player.getUniqueID(), msg);
            return;
        }
        try {
            player.addChatMessage(msg);
        } catch (Throwable ignored) {
            // Headless test safety.
        }
    }

    private static void sendOpenPacket(EntityPlayerMP player, PacketSmartTerminalOpen pkt) {
        if (player == null || pkt == null) {
            return;
        }
        TestPacketSink sink = testPacketSink;
        if (sink != null) {
            sink.onOpenPacket(player.getUniqueID(), pkt);
            return;
        }
        SmartTerminalPackets.getChannel()
            .sendTo(pkt, player);
    }

    private static void sendFramePacket(EntityPlayerMP player, PacketSmartTerminalFrame pkt) {
        if (player == null || pkt == null) {
            return;
        }
        TestPacketSink sink = testPacketSink;
        if (sink != null) {
            sink.onFramePacket(player.getUniqueID(), pkt);
            return;
        }
        SmartTerminalPackets.getChannel()
            .sendTo(pkt, player);
    }
}
