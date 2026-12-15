package com.ocriscv.audio;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.item.ItemStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.ChatComponentTranslation;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.MathHelper;

import com.ocriscv.OcRiscVConfig;

/**
 * Authoritative server-side orchestrator for the Full-Duplex Virtual Audio Subsystem:
 * <ul>
 * <li>Registers active VM audio hosts ({@link AudioHostChannel} + {@link SoundCardEnvironment}).</li>
 * <li>Routes zero-copy same-JVM singleplayer playback/capture through {@link AudioLocalBridge},
 * while transparently encoding Opus/IMA-ADPCM AT MOST ONCE per host and fanning out to remote
 * multiplayer listeners via {@link AudioStreamExecutor}.</li>
 * <li>Enforces strict Headphone/Headset privacy &amp; hand-active gates, Anti-Double-Echo speaker
 * suppression, DTX silence termination (0 B/s idle), and anti-DoS microphone uplink limits.</li>
 * <li>Mixes authorized Headset Boom-Mic streams ({@code 1.0f}) and nearby unmuted Standalone
 * Microphone streams (smooth 3D {@code cos^2} distance attenuation, skipping players already
 * contributing via Headset Mic to the same host) in {@code float[960]} with a smooth soft-knee
 * limiter above {@code 0.85} full-scale into each host's capture ring buffer.</li>
 * </ul>
 *
 * <p>
 * Strictly dedicated-server safe (zero client, LWJGL, or {@code javax.sound} imports).
 */
public final class AudioServerManager {

    public static final int FRAME_SAMPLES = AudioHostChannel.PACKET_FRAME_SAMPLES; // 960
    public static final float SOFT_KNEE_THRESHOLD = 0.85f;
    private static final int MAX_DRAIN_FRAMES_PER_TICK = 12; // up to 240 ms per 50 ms MC server tick
    private static final int PARTIAL_TAIL_FADE_OUT_FRAMES = 96; // 2 ms @ 48 kHz anti-click ramp before zero-pad
    private static final int BATCH_FRAMES_PER_PACKET = 2; // 40 ms batched = 25 pkt/s
    private static final long RATE_WINDOW_NANOS = 1_000_000_000L;

    /** A single weighted 20 ms (960-sample) mono microphone contribution to a host capture mix. */
    public static final class CaptureContribution {

        public final UUID playerUuid;
        public final short[] mono960;
        public final float gain;
        public final boolean headsetMic;

        public CaptureContribution(UUID playerUuid, short[] mono960, float gain, boolean headsetMic) {
            this.playerUuid = playerUuid;
            this.mono960 = mono960;
            this.gain = gain;
            this.headsetMic = headsetMic;
        }
    }

    /** Per-player server-side audio session tracking codec capability, mic consent, and uplink decoding. */
    public static final class PlayerAudioSession {

        public final UUID playerUuid;
        public volatile boolean opusCapable;
        public volatile boolean roomMicArmed;
        public volatile boolean authorizedHeadsetMic;
        public volatile boolean authorizedRoomMic;
        public volatile UUID authorizedHeadsetHostUuid;
        public volatile boolean localDirect;
        public volatile boolean outOfRangeNotified;
        public volatile boolean portableOutOfRangeNotified;

        // Per-player rate limiter (<= 60 pkt/s)
        private long rateWindowStartNanos;
        private int ratePacketCount;

        // Server-side uplink Opus decoder & decoded 48 kHz mono ring
        private boolean closed;
        private long opusDecHandle;
        private final AudioDirectRingBuffer decodedMicRing = new AudioDirectRingBuffer(
            4096,
            1,
            AudioDirectRingBuffer.OverrunPolicy.DROP_OLDEST);
        private final short[] decScratch = new short[FRAME_SAMPLES];

        // Last sent PacketAudioMicControl beacon state
        private byte lastControlFlags = (byte) 0xFF;
        private UUID lastControlHost;
        private int controlHeartbeatTicks;

        public PlayerAudioSession(UUID playerUuid) {
            this.playerUuid = playerUuid;
        }

        public synchronized boolean allowMicUplinkPacket(long nowNanos) {
            if (rateWindowStartNanos == 0L || (nowNanos - rateWindowStartNanos) >= RATE_WINDOW_NANOS) {
                rateWindowStartNanos = nowNanos;
                ratePacketCount = 1;
                return true;
            }
            if (ratePacketCount >= AudioPackets.MAX_MIC_UPLINK_PACKETS_PER_SEC) {
                return false;
            }
            ratePacketCount++;
            return true;
        }

        public synchronized int decodeAndQueueUplink(PacketAudioMicUplink pkt) {
            if (closed || pkt == null || pkt.frames == null || pkt.frames.length == 0) {
                return 0;
            }
            int totalFramesWritten = 0;
            for (int i = 0; i < pkt.frames.length; i++) {
                byte[] frameBytes = pkt.frames[i];
                if (frameBytes == null || frameBytes.length == 0) {
                    continue;
                }
                int decoded = 0;
                if (pkt.codec == AudioPackets.CODEC_OPUS && NativeAudioBridge.isOpusAvailable()) {
                    if (opusDecHandle == 0L) {
                        opusDecHandle = NativeAudioBridge.createDecoder(AudioHostChannel.CANONICAL_SAMPLE_RATE, 1);
                    }
                    if (opusDecHandle != 0L) {
                        decoded = NativeAudioBridge
                            .decodeFrame(opusDecHandle, frameBytes, 0, frameBytes.length, decScratch, 0, FRAME_SAMPLES);
                    }
                } else if (pkt.codec == AudioPackets.CODEC_ADPCM) {
                    decoded = ImaAdpcmCodec
                        .decodeFrame(frameBytes, 0, frameBytes.length, FRAME_SAMPLES, 1, decScratch, 0);
                } else if (pkt.codec == AudioPackets.CODEC_PCM && frameBytes.length >= FRAME_SAMPLES * 2) {
                    for (int s = 0; s < FRAME_SAMPLES; s++) {
                        int lo = frameBytes[s * 2] & 0xFF;
                        int hi = frameBytes[s * 2 + 1];
                        decScratch[s] = (short) (lo | (hi << 8));
                    }
                    decoded = FRAME_SAMPLES;
                }
                if (decoded > 0) {
                    totalFramesWritten += decodedMicRing.writeFrames(decScratch, 0, decoded);
                }
            }
            return totalFramesWritten;
        }

        public int readUplinkMonoFrame(short[] dst960) {
            if (localDirect) {
                AudioDirectRingBuffer localUplink = AudioLocalBridge.getUplink(playerUuid);
                if (localUplink != null && localUplink.availableFrames() >= FRAME_SAMPLES) {
                    return localUplink.readFrames(dst960, 0, FRAME_SAMPLES);
                }
            }
            if (decodedMicRing.availableFrames() >= FRAME_SAMPLES) {
                return decodedMicRing.readFrames(dst960, 0, FRAME_SAMPLES);
            }
            return 0;
        }

        public void clearUplinkBuffers() {
            decodedMicRing.clear();
            if (localDirect) {
                AudioDirectRingBuffer localUplink = AudioLocalBridge.getUplink(playerUuid);
                if (localUplink != null) {
                    localUplink.clear();
                }
            }
        }

        public synchronized void close() {
            closed = true;
            if (opusDecHandle != 0L) {
                NativeAudioBridge.destroyDecoder(opusDecHandle);
                opusDecHandle = 0L;
            }
            decodedMicRing.deactivate();
        }
    }

    /** Server-side active VM audio host registration. */
    public static final class RegisteredAudioHost {

        public final UUID audioNodeUuid;
        public final AudioHostChannel channel;
        public volatile SoundCardEnvironment soundCard;
        public volatile int dimId;
        public volatile double hostX;
        public volatile double hostY;
        public volatile double hostZ;

        final AudioStreamExecutor.HostEncoderContext encoderCtx = new AudioStreamExecutor.HostEncoderContext();
        final ConcurrentLinkedQueue<Runnable> encodeQueue = new ConcurrentLinkedQueue<Runnable>();
        final AtomicBoolean encodeScheduled = new AtomicBoolean(false);
        volatile boolean closed;
        final AtomicInteger streamEpoch = new AtomicInteger(1);
        final AtomicInteger playbackSeq = new AtomicInteger(0);
        final AtomicInteger pairedHeadphoneCount = new AtomicInteger(0);

        boolean wasStreamingAudio;
        boolean localDownlinkAttached;
        final Set<UUID> activeRemoteHeadphoneListeners = new HashSet<UUID>();
        final Set<SpeakerListenKey> activeRemoteSpeakerListeners = new HashSet<SpeakerListenKey>();
        final Set<PortableListenKey> activeRemotePortableListeners = new HashSet<PortableListenKey>();
        final Set<UUID> activeLocalHeadphoneListeners = new HashSet<UUID>();
        final Set<SpeakerListenKey> activeLocalSpeakerListeners = new HashSet<SpeakerListenKey>();
        final Set<PortableListenKey> activeLocalPortableListeners = new HashSet<PortableListenKey>();

        // Reusable per-tick buffers (server thread only)
        final short[][] drainedStereo = new short[MAX_DRAIN_FRAMES_PER_TICK][FRAME_SAMPLES * 2];
        final int[] drainedFrameCounts = new int[MAX_DRAIN_FRAMES_PER_TICK];
        final short[] mixedCaptureMono = new short[FRAME_SAMPLES];

        RegisteredAudioHost(UUID audioNodeUuid, AudioHostChannel channel, SoundCardEnvironment soundCard, int dimId,
            double hostX, double hostY, double hostZ) {
            this.audioNodeUuid = audioNodeUuid;
            this.channel = channel;
            this.soundCard = soundCard;
            this.dimId = dimId;
            this.hostX = hostX;
            this.hostY = hostY;
            this.hostZ = hostZ;
        }

        void enqueueEncodeTask(Runnable task) {
            if (closed || task == null) {
                return;
            }
            encodeQueue.offer(task);
            scheduleEncodeDrain();
        }

        private void scheduleEncodeDrain() {
            if (closed || !encodeScheduled.compareAndSet(false, true)) {
                return;
            }
            boolean submitted = AudioStreamExecutor.submit(new Runnable() {

                @Override
                public void run() {
                    try {
                        Runnable next;
                        while (!closed && (next = encodeQueue.poll()) != null) {
                            try {
                                next.run();
                            } catch (Throwable ignored) {}
                        }
                    } finally {
                        encodeScheduled.set(false);
                        if (!closed && !encodeQueue.isEmpty()) {
                            scheduleEncodeDrain();
                        }
                    }
                }
            });
            if (!submitted) {
                encodeScheduled.set(false);
            }
        }

        void close() {
            closed = true;
            encodeQueue.clear();
            if (localDownlinkAttached) {
                channel.detachLocalDownlink(audioNodeUuid);
                AudioLocalBridge.removeDownlink(audioNodeUuid);
                localDownlinkAttached = false;
            }
            encoderCtx.close();
        }
    }

    private static final ConcurrentHashMap<UUID, RegisteredAudioHost> HOSTS = new ConcurrentHashMap<UUID, RegisteredAudioHost>();
    private static final ConcurrentHashMap<UUID, PlayerAudioSession> SESSIONS = new ConcurrentHashMap<UUID, PlayerAudioSession>();
    private static final ConcurrentLinkedQueue<UUID> PENDING_REMOVED_HOSTS = new ConcurrentLinkedQueue<UUID>();

    /** Package-private packet capture hook for headless unit tests (always null in production). */
    interface TestPacketSink {

        void onPacket(UUID playerUuid, PacketAudioStream pkt);
    }

    /** Package-private chat capture hook for headless unit tests (always null in production). */
    interface TestChatSink {

        void onChat(UUID playerUuid, ChatComponentTranslation msg);
    }

    private static volatile TestPacketSink testPacketSink;
    private static volatile TestChatSink testChatSink;

    static void setTestPacketSink(TestPacketSink sink) {
        testPacketSink = sink;
    }

    static void setTestChatSink(TestChatSink sink) {
        testChatSink = sink;
    }

    private static void sendPacketToPlayer(UUID playerUuid, EntityPlayerMP player, PacketAudioStream pkt) {
        TestPacketSink sink = testPacketSink;
        if (sink != null) {
            sink.onPacket(playerUuid, pkt);
            return;
        }
        if (player != null) {
            try {
                AudioPackets.getChannel()
                    .sendTo(pkt, player);
            } catch (Throwable ignored) {}
        }
    }

    private AudioServerManager() {}

    // -------------------------------------------------------------------------
    // Host Registration & Lifecycle
    // -------------------------------------------------------------------------

    public static void registerHost(UUID audioNodeUuid, AudioHostChannel channel, SoundCardEnvironment soundCard,
        int dimId, double x, double y, double z) {
        if (audioNodeUuid == null || channel == null) {
            return;
        }
        RegisteredAudioHost existing = HOSTS.get(audioNodeUuid);
        if (existing != null && existing.channel == channel) {
            existing.soundCard = soundCard;
            existing.dimId = dimId;
            existing.hostX = x;
            existing.hostY = y;
            existing.hostZ = z;
            return;
        }
        RegisteredAudioHost created = new RegisteredAudioHost(audioNodeUuid, channel, soundCard, dimId, x, y, z);
        RegisteredAudioHost prev = HOSTS.put(audioNodeUuid, created);
        if (prev != null && prev != created) {
            prev.close();
        }
    }

    public static void unregisterHost(UUID audioNodeUuid) {
        if (audioNodeUuid == null) {
            return;
        }
        RegisteredAudioHost removed = HOSTS.remove(audioNodeUuid);
        if (removed != null) {
            removed.close();
            PENDING_REMOVED_HOSTS.offer(audioNodeUuid);
        }
    }

    public static RegisteredAudioHost getHost(UUID audioNodeUuid) {
        return (audioNodeUuid != null) ? HOSTS.get(audioNodeUuid) : null;
    }

    public static int getPairedHeadphoneCount(UUID audioNodeUuid) {
        RegisteredAudioHost h = (audioNodeUuid != null) ? HOSTS.get(audioNodeUuid) : null;
        return (h != null) ? h.pairedHeadphoneCount.get() : 0;
    }

    public static int getRegisteredHostCount() {
        return HOSTS.size();
    }

    /**
     * Releases all server audio hosts, native encoder/decoder handles, sessions, local rings, and
     * queued tasks. Called on {@code FMLServerAboutToStartEvent} and {@code FMLServerStoppedEvent}.
     */
    public static void clearAll() {
        for (RegisteredAudioHost h : HOSTS.values()) {
            if (h != null) {
                h.close();
            }
        }
        HOSTS.clear();
        for (PlayerAudioSession s : SESSIONS.values()) {
            if (s != null) {
                s.close();
            }
        }
        SESSIONS.clear();
        PENDING_REMOVED_HOSTS.clear();
        testPacketSink = null;
        testChatSink = null;
        AudioPackets.clearServerTasks();
        AudioLocalBridge.clearAll();
        AudioStreamExecutor.shutdown();
    }

    // -------------------------------------------------------------------------
    // Pure Static Rules & Capture Mixer (Unit-Testable Without MinecraftServer)
    // -------------------------------------------------------------------------

    /**
     * Anti-Double-Echo rule: returns {@code true} if Speaker playback from {@code speakerHostUuid}
     * MUST be suppressed for a player currently listening to {@code activeHeadphoneHostUuid} via
     * active paired Headphones/Headset.
     */
    public static boolean shouldSuppressSpeakerForPlayer(UUID speakerHostUuid, UUID activeHeadphoneHostUuid) {
        return speakerHostUuid != null && speakerHostUuid.equals(activeHeadphoneHostUuid);
    }

    /**
     * Evaluates whether a player holding active paired Headphones/Headset is within the configured
     * wireless range and same dimension as their paired host (preferring the live registered host
     * coordinates and falling back to ItemStack NBT coordinates if the host is not currently
     * registered).
     */
    public static boolean isPlayerWithinHeadphoneRange(ItemStack held, int playerDim, double px, double py, double pz,
        RegisteredAudioHost registeredHost, double maxHpRange) {
        if (!ItemHeadphones.isActivePlaybackEligible(held) || Double.isNaN(maxHpRange) || maxHpRange <= 0.0D) {
            return false;
        }
        if (registeredHost != null) {
            if (playerDim != registeredHost.dimId) {
                return false;
            }
            double dx = px - registeredHost.hostX;
            double dy = py - registeredHost.hostY;
            double dz = pz - registeredHost.hostZ;
            return (dx * dx + dy * dy + dz * dz) <= (maxHpRange * maxHpRange);
        }
        return ItemHeadphones.isWithinWirelessRange(held, playerDim, px, py, pz, maxHpRange);
    }

    /**
     * Evaluates headphone wireless range for one player, managing per-session debounced out-of-range
     * chat notifications and immediate {@code STREAM_FLAG_SILENCE_END | STREAM_FLAG_HARD_STOP}
     * emission when crossing out of range or switching dimensions.
     *
     * @return the active in-range registered host UUID, or {@code null} if not eligible / out of range
     */
    static UUID evaluatePlayerHeadphoneRange(UUID pid, EntityPlayerMP player, PlayerAudioSession session,
        ItemStack held, int playerDim, double px, double py, double pz, double maxHpRange) {
        if (!ItemHeadphones.isActivePlaybackEligible(held)) {
            if (session != null) {
                session.outOfRangeNotified = false;
            }
            return null;
        }
        UUID bound = ItemHeadphones.getBoundNodeUuid(held);
        RegisteredAudioHost host = (bound != null) ? HOSTS.get(bound) : null;
        if (isPlayerWithinHeadphoneRange(held, playerDim, px, py, pz, host, maxHpRange)) {
            if (session != null) {
                session.outOfRangeNotified = false;
            }
            return (host != null) ? bound : null;
        }
        if (session != null && !session.outOfRangeNotified) {
            session.outOfRangeNotified = true;
            ChatComponentTranslation warn = new ChatComponentTranslation(
                "chat.ocriscv.audio.out_of_range",
                Integer.valueOf((int) Math.round(maxHpRange)));
            warn.getChatStyle()
                .setColor(EnumChatFormatting.GOLD);
            TestChatSink chatSink = testChatSink;
            if (chatSink != null) {
                chatSink.onChat(pid, warn);
            } else if (player != null) {
                player.addChatMessage(warn);
            }
            if (bound != null && (player != null || testPacketSink != null)) {
                int epoch = (host != null) ? host.streamEpoch.get() : 0;
                int seq = (host != null) ? host.playbackSeq.get() : 0;
                byte hardStopFlags = (byte) (AudioPackets.STREAM_FLAG_SILENCE_END | AudioPackets.STREAM_FLAG_HARD_STOP);
                sendPacketToPlayer(
                    pid,
                    player,
                    new PacketAudioStream(
                        bound,
                        AudioPackets.MODE_HEADPHONES,
                        0,
                        0,
                        0,
                        0.0f,
                        0.0f,
                        epoch,
                        seq,
                        AudioPackets.CODEC_PCM,
                        (byte) 2,
                        AudioHostChannel.CANONICAL_SAMPLE_RATE,
                        hardStopFlags,
                        null));
            }
        }
        return null;
    }

    /** Active in-range carrier of a hands-free Portable Speaker for a specific VM audio host. */
    public static final class PortableSpeakerCarrier {

        public final UUID carrierUuid;
        public final int dimId;
        public final double posX;
        public final double posY;
        public final double posZ;
        public final int blockX;
        public final int blockY;
        public final int blockZ;

        public PortableSpeakerCarrier(UUID carrierUuid, int dimId, double posX, double posY, double posZ) {
            this.carrierUuid = carrierUuid;
            this.dimId = dimId;
            this.posX = posX;
            this.posY = posY;
            this.posZ = posZ;
            this.blockX = MathHelper.floor_double(posX);
            this.blockY = MathHelper.floor_double(posY + 1.0D);
            this.blockZ = MathHelper.floor_double(posZ);
        }
    }

    /** Resolved Portable Speaker playback target for a single listener on a given tick. */
    public static final class PortableBroadcastRecipient {

        public final int x;
        public final int y;
        public final int z;
        public final float maxRange;
        public final float volume;
        public final boolean selfCarrier;

        public PortableBroadcastRecipient(int x, int y, int z, float maxRange, float volume, boolean selfCarrier) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.maxRange = maxRange;
            this.volume = volume;
            this.selfCarrier = selfCarrier;
        }
    }

    /**
     * Evaluates whether a carrier with an active paired Portable Speaker is within the configured
     * wireless range and same dimension as their paired host (preferring live registered host
     * coordinates and falling back to ItemStack NBT coordinates if unregistered).
     */
    public static boolean isPlayerWithinPortableSpeakerRange(ItemStack speakerStack, int playerDim, double px,
        double py, double pz, RegisteredAudioHost registeredHost, double maxRange) {
        if (!ItemPortableSpeaker.isActivePlaybackEligible(speakerStack) || Double.isNaN(maxRange)
            || maxRange <= 0.0D) {
            return false;
        }
        if (registeredHost != null) {
            if (playerDim != registeredHost.dimId) {
                return false;
            }
            double dx = px - registeredHost.hostX;
            double dy = py - registeredHost.hostY;
            double dz = pz - registeredHost.hostZ;
            return (dx * dx + dy * dy + dz * dz) <= (maxRange * maxRange);
        }
        return ItemPortableSpeaker.isWithinWirelessRange(speakerStack, playerDim, px, py, pz, maxRange);
    }

    /**
     * Evaluates Portable Speaker wireless range for one player across all active carried/Baubles
     * Portable Speakers, managing debounced out-of-range warnings and immediate
     * {@code STREAM_FLAG_SILENCE_END | STREAM_FLAG_HARD_STOP} cutoff on range/dimension exit.
     *
     * @return list of active in-range registered host UUIDs carried by this player
     */
    static List<UUID> evaluatePlayerPortableSpeakerRanges(UUID pid, EntityPlayerMP player, PlayerAudioSession session,
        List<ItemStack> activeSpeakers, int playerDim, double px, double py, double pz, double maxRange) {
        if (activeSpeakers == null || activeSpeakers.isEmpty()) {
            if (session != null) {
                session.portableOutOfRangeNotified = false;
            }
            return Collections.emptyList();
        }
        List<UUID> inRangeRegisteredHosts = null;
        List<UUID> outOfRangeHosts = null;
        for (int i = 0; i < activeSpeakers.size(); i++) {
            ItemStack stack = activeSpeakers.get(i);
            if (!ItemPortableSpeaker.isActivePlaybackEligible(stack)) {
                continue;
            }
            UUID bound = ItemPortableSpeaker.getBoundNodeUuid(stack);
            if (bound == null) {
                continue;
            }
            RegisteredAudioHost host = HOSTS.get(bound);
            if (isPlayerWithinPortableSpeakerRange(stack, playerDim, px, py, pz, host, maxRange)) {
                if (host != null) {
                    if (inRangeRegisteredHosts == null) {
                        inRangeRegisteredHosts = new ArrayList<UUID>(2);
                    }
                    inRangeRegisteredHosts.add(bound);
                }
            } else {
                if (outOfRangeHosts == null) {
                    outOfRangeHosts = new ArrayList<UUID>(2);
                }
                outOfRangeHosts.add(bound);
            }
        }
        if (outOfRangeHosts == null || outOfRangeHosts.isEmpty()) {
            if (session != null) {
                session.portableOutOfRangeNotified = false;
            }
        } else if (session != null && !session.portableOutOfRangeNotified) {
            session.portableOutOfRangeNotified = true;
            ChatComponentTranslation warn = new ChatComponentTranslation(
                "chat.ocriscv.portable_speaker.out_of_range",
                Integer.valueOf((int) Math.round(maxRange)));
            warn.getChatStyle()
                .setColor(EnumChatFormatting.GOLD);
            TestChatSink chatSink = testChatSink;
            if (chatSink != null) {
                chatSink.onChat(pid, warn);
            } else if (player != null) {
                player.addChatMessage(warn);
            }
            if (player != null || testPacketSink != null) {
                byte hardStopFlags = (byte) (AudioPackets.STREAM_FLAG_SILENCE_END | AudioPackets.STREAM_FLAG_HARD_STOP
                    | AudioPackets.STREAM_FLAG_PORTABLE_SELF);
                for (int i = 0; i < outOfRangeHosts.size(); i++) {
                    UUID bound = outOfRangeHosts.get(i);
                    RegisteredAudioHost host = HOSTS.get(bound);
                    int epoch = (host != null) ? host.streamEpoch.get() : 0;
                    int seq = (host != null) ? host.playbackSeq.get() : 0;
                    sendPacketToPlayer(
                        pid,
                        player,
                        new PacketAudioStream(
                            bound,
                            AudioPackets.MODE_PORTABLE_SPEAKER,
                            0,
                            0,
                            0,
                            1.0f,
                            0.0f,
                            epoch,
                            seq,
                            AudioPackets.CODEC_PCM,
                            (byte) 1,
                            AudioHostChannel.CANONICAL_SAMPLE_RATE,
                            hardStopFlags,
                            null));
                }
            }
        }
        return (inRangeRegisteredHosts != null) ? inRangeRegisteredHosts : Collections.<UUID>emptyList();
    }

    /**
     * Resolves whether {@code listenerUuid} should hear a Portable Speaker broadcasting
     * {@code hostUuid} from any carrier in {@code carriers}, enforcing Anti-Double-Echo against
     * active Headphones for the same host and 3D {@code PORTABLE_SPEAKER_HEAR_RANGE + 4} culling.
     */
    public static PortableBroadcastRecipient resolvePortableSpeakerRecipientForListener(UUID hostUuid,
        UUID listenerUuid, UUID listenerActiveHpHost, int listenerDim, double lx, double ly, double lz,
        List<PortableSpeakerCarrier> carriers) {
        if (hostUuid == null || listenerUuid == null || carriers == null || carriers.isEmpty()) {
            return null;
        }
        if (shouldSuppressSpeakerForPlayer(hostUuid, listenerActiveHpHost)) {
            return null;
        }
        // 1. If the listener themselves is carrying an active in-range Portable Speaker for this host,
        //    play smoothly as self-carrier (zero jitter, no double echo from other carriers).
        for (int i = 0; i < carriers.size(); i++) {
            PortableSpeakerCarrier c = carriers.get(i);
            if (c != null && listenerUuid.equals(c.carrierUuid)) {
                return new PortableBroadcastRecipient(
                    c.blockX,
                    c.blockY,
                    c.blockZ,
                    ItemPortableSpeaker.PORTABLE_SPEAKER_HEAR_RANGE,
                    1.0f,
                    true);
            }
        }
        // 2. Otherwise pick the nearest active carrier in the same dimension within 16 + 4 blocks.
        double maxHear = ItemPortableSpeaker.PORTABLE_SPEAKER_HEAR_RANGE + 4.0D;
        double maxHearSq = maxHear * maxHear;
        PortableSpeakerCarrier nearest = null;
        double nearestDistSq = Double.MAX_VALUE;
        for (int i = 0; i < carriers.size(); i++) {
            PortableSpeakerCarrier c = carriers.get(i);
            if (c == null || c.dimId != listenerDim) {
                continue;
            }
            double dx = lx - c.posX;
            double dy = ly - (c.posY + 1.0D);
            double dz = lz - c.posZ;
            double distSq = dx * dx + dy * dy + dz * dz;
            if (distSq <= maxHearSq && distSq < nearestDistSq) {
                nearestDistSq = distSq;
                nearest = c;
            }
        }
        if (nearest == null) {
            return null;
        }
        return new PortableBroadcastRecipient(
            nearest.blockX,
            nearest.blockY,
            nearest.blockZ,
            ItemPortableSpeaker.PORTABLE_SPEAKER_HEAR_RANGE,
            1.0f,
            false);
    }

    /**
     * Smooth soft-knee limiter mapping normalized audio {@code x} (where {@code 1.0f} = full scale
     * 32767) linearly for {@code |x| <= 0.85f} and softly compressing via {@code tanh} above
     * {@code 0.85f} so multi-speaker capture mixes never harshly clip or wrap.
     */
    public static float softKneeLimitSample(float normalized) {
        float abs = Math.abs(normalized);
        if (abs <= SOFT_KNEE_THRESHOLD) {
            return normalized;
        }
        float kneeSpan = 1.0f - SOFT_KNEE_THRESHOLD; // 0.15f
        float limited = SOFT_KNEE_THRESHOLD + kneeSpan * (float) Math.tanh((abs - SOFT_KNEE_THRESHOLD) / kneeSpan);
        return (normalized < 0.0f) ? -limited : limited;
    }

    /**
     * Mixes multiple 20 ms (960-sample) mono microphone contributions into {@code dstMono960} using
     * {@code float[960]} accumulation and soft-knee limiting above {@code 0.85} FS, automatically
     * deduplicating any player who contributes via both Headset Mic and a nearby Standalone
     * Microphone (preferring Headset Mic to prevent echo!).
     *
     * @return number of active contributions mixed into {@code dstMono960}
     */
    public static int mixCaptureStreams(List<CaptureContribution> contributions, short[] dstMono960) {
        if (dstMono960 == null || dstMono960.length < FRAME_SAMPLES) {
            return 0;
        }
        if (contributions == null || contributions.isEmpty()) {
            Arrays.fill(dstMono960, 0, FRAME_SAMPLES, (short) 0);
            return 0;
        }

        // First identify players contributing via Headset Mic so their room-mic pickup is skipped.
        Set<UUID> headsetPlayers = new HashSet<UUID>();
        for (int i = 0; i < contributions.size(); i++) {
            CaptureContribution c = contributions.get(i);
            if (c != null && c.headsetMic && c.playerUuid != null && c.mono960 != null
                && c.mono960.length >= FRAME_SAMPLES && c.gain > 0.0f) {
                headsetPlayers.add(c.playerUuid);
            }
        }

        float[] acc = new float[FRAME_SAMPLES];
        int mixedCount = 0;
        for (int i = 0; i < contributions.size(); i++) {
            CaptureContribution c = contributions.get(i);
            if (c == null || c.mono960 == null || c.mono960.length < FRAME_SAMPLES || c.gain <= 0.0005f) {
                continue;
            }
            if (!c.headsetMic && c.playerUuid != null && headsetPlayers.contains(c.playerUuid)) {
                continue; // Anti-echo: already contributing via Headset Boom Mic to this host!
            }
            float g = c.gain;
            short[] src = c.mono960;
            for (int s = 0; s < FRAME_SAMPLES; s++) {
                acc[s] += (src[s] / 32767.0f) * g;
            }
            mixedCount++;
        }

        if (mixedCount == 0) {
            Arrays.fill(dstMono960, 0, FRAME_SAMPLES, (short) 0);
            return 0;
        }

        for (int s = 0; s < FRAME_SAMPLES; s++) {
            float limited = softKneeLimitSample(acc[s]);
            int iv = Math.round(limited * 32767.0f);
            if (iv > 32767) {
                iv = 32767;
            } else if (iv < -32768) {
                iv = -32768;
            }
            dstMono960[s] = (short) iv;
        }
        return mixedCount;
    }

    // -------------------------------------------------------------------------
    // Packet Handlers (Server-Validated)
    // -------------------------------------------------------------------------

    /**
     * Handles {@link PacketAudioClientState} strictly on the Minecraft server thread.
     */
    public static void onClientStateOnServerThread(EntityPlayerMP player, byte flags) {
        if (player == null) {
            return;
        }
        UUID pid = player.getUniqueID();
        PlayerAudioSession session = getOrCreateSession(pid);
        session.opusCapable = (flags & AudioPackets.CLIENT_FLAG_OPUS_CAPABLE) != 0;
        session.roomMicArmed = (flags & AudioPackets.CLIENT_FLAG_ROOM_MIC_ARMED) != 0;
        session.localDirect = isLocalDirectPlayer(player);

        if ((flags & AudioPackets.CLIENT_FLAG_TOGGLE_HEADSET_MIC) != 0) {
            handleToggleHeadsetMicAction(player);
        }
    }

    /**
     * Authoritatively toggles Headset boom microphone for a player whose Headset is held in hand,
     * worn in the Helmet armor slot, or equipped in a Baubles / Baubles-Expanded slot, and syncs
     * the updated NBT back cleanly.
     */
    static boolean handleToggleHeadsetMicAction(EntityPlayer player) {
        if (player == null) {
            return false;
        }
        ItemHeadphones.LocatedHeadphones located = ItemHeadphones.locatePrimaryToggleableHeadphones(player);
        if (located == null || !ItemHeadphones.isAnyHeadphones(located.stack)) {
            return false;
        }
        ItemStack target = located.stack;
        if (!ItemHeadphones.hasBoomMic(target)) {
            ItemHeadphones.setMicOn(target, false);
            located.syncIfNeeded(player);
            player.addChatMessage(new ChatComponentTranslation("chat.ocriscv.audio.no_mic"));
            return false;
        }
        if (!ItemHeadphones.isPowerOn(target)) {
            player.addChatMessage(new ChatComponentTranslation("chat.ocriscv.audio.power_required"));
            return false;
        }
        boolean next = !ItemHeadphones.isMicOn(target);
        ItemHeadphones.setMicOn(target, next);
        located.syncIfNeeded(player);
        player.addChatMessage(
            new ChatComponentTranslation(next ? "chat.ocriscv.audio.mic_on" : "chat.ocriscv.audio.mic_off"));
        return true;
    }

    /**
     * Handles {@link PacketAudioMicUplink} with strict anti-DoS rate limiting, format checking, and
     * server-authorized Headset/Room-Mic gating.
     */
    public static boolean onMicUplinkPacket(EntityPlayerMP player, PacketAudioMicUplink pkt) {
        if (player == null || pkt == null || pkt.oversizedOrMalformed) {
            return false;
        }
        if (pkt.channels != 1 || pkt.sampleRate != AudioHostChannel.CANONICAL_SAMPLE_RATE) {
            return false;
        }
        UUID pid = player.getUniqueID();
        PlayerAudioSession session = SESSIONS.get(pid);
        if (session == null) {
            return false;
        }
        if (!session.allowMicUplinkPacket(System.nanoTime())) {
            return false; // Rate-limit exceeded (> 60 pkt/s)
        }
        if ((pkt.flags & AudioPackets.MIC_FLAG_TALK_END) != 0) {
            session.clearUplinkBuffers();
            return true;
        }
        boolean wantHeadset = (pkt.flags & AudioPackets.MIC_FLAG_HEADSET) != 0;
        boolean wantRoom = (pkt.flags & AudioPackets.MIC_FLAG_ROOM) != 0;
        boolean allowed = (wantHeadset && session.authorizedHeadsetMic) || (wantRoom && session.authorizedRoomMic);
        if (!allowed) {
            return false;
        }
        return session.decodeAndQueueUplink(pkt) > 0;
    }

    private static PlayerAudioSession getOrCreateSession(UUID playerUuid) {
        PlayerAudioSession s = SESSIONS.get(playerUuid);
        if (s != null) {
            return s;
        }
        PlayerAudioSession created = new PlayerAudioSession(playerUuid);
        PlayerAudioSession race = SESSIONS.putIfAbsent(playerUuid, created);
        return (race != null) ? race : created;
    }

    public static boolean isLocalDirectPlayer(EntityPlayerMP player) {
        if (OcRiscVConfig.audioForceNetworkCodecInSingleplayer || player == null
            || player.playerNetServerHandler == null
            || player.playerNetServerHandler.netManager == null) {
            return false;
        }
        return player.playerNetServerHandler.netManager.isLocalChannel();
    }

    // -------------------------------------------------------------------------
    // Minecraft Server Tick (20 TPS, Server Thread Only)
    // -------------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    public static void tickServer() {
        AudioPackets.drainServerTasks();

        MinecraftServer server;
        try {
            server = MinecraftServer.getServer();
        } catch (Throwable ignored) {
            return;
        }
        if (server == null || server.getConfigurationManager() == null) {
            return;
        }
        List<EntityPlayerMP> players = server.getConfigurationManager().playerEntityList;
        if (players == null) {
            return;
        }

        // 1. Prune sessions for disconnected players
        Set<UUID> onlineIds = new HashSet<UUID>(players.size() * 2);
        for (int i = 0; i < players.size(); i++) {
            EntityPlayerMP p = players.get(i);
            if (p != null) {
                onlineIds.add(p.getUniqueID());
            }
        }
        for (Iterator<Map.Entry<UUID, PlayerAudioSession>> it = SESSIONS.entrySet().iterator(); it.hasNext();) {
            Map.Entry<UUID, PlayerAudioSession> entry = it.next();
            if (!onlineIds.contains(entry.getKey())) {
                entry.getValue()
                    .close();
                AudioLocalBridge.removeUplink(entry.getKey());
                it.remove();
            }
        }

        // 1b. Notify online players to immediately silence streams from hosts that just unregistered
        UUID removedHostId;
        while ((removedHostId = PENDING_REMOVED_HOSTS.poll()) != null) {
            if (HOSTS.containsKey(removedHostId)) {
                continue;
            }
            sendWildcardSilenceForRemovedHost(removedHostId, players);
        }

        double maxHpRange = OcRiscVConfig.getAudioHeadphoneRangeClamped();

        if (HOSTS.isEmpty()) {
            // Ensure any remaining player capture beacons are turned off cleanly & maintain out-of-range state
            for (int i = 0; i < players.size(); i++) {
                EntityPlayerMP p = players.get(i);
                if (p == null) {
                    continue;
                }
                UUID pid = p.getUniqueID();
                ItemStack activeHp = ItemHeadphones.findActiveHeadphones(p);
                List<ItemStack> activePortable = ItemPortableSpeaker.findActivePortableSpeakers(p);
                PlayerAudioSession s = SESSIONS.get(pid);
                if (s == null && (ItemHeadphones.isActivePlaybackEligible(activeHp) || !activePortable.isEmpty())) {
                    s = getOrCreateSession(pid);
                }
                if (s != null) {
                    evaluatePlayerHeadphoneRange(pid, p, s, activeHp, p.dimension, p.posX, p.posY, p.posZ, maxHpRange);
                    evaluatePlayerPortableSpeakerRanges(
                        pid,
                        p,
                        s,
                        activePortable,
                        p.dimension,
                        p.posX,
                        p.posY,
                        p.posZ,
                        maxHpRange);
                    s.authorizedHeadsetMic = false;
                    s.authorizedRoomMic = false;
                    s.authorizedHeadsetHostUuid = null;
                    sendMicControlIfNeeded(p, s, null, (byte) 0);
                }
            }
            return;
        }

        // 2. Evaluate active headphone/headset (held, Helmet slot, or Baubles) & hands-free Portable Speaker eligibility
        Map<UUID, UUID> playerActiveHpHost = new HashMap<UUID, UUID>();
        Map<UUID, Boolean> playerActiveHeadsetMic = new HashMap<UUID, Boolean>();
        Map<UUID, EntityPlayerMP> playerById = new HashMap<UUID, EntityPlayerMP>();
        Map<UUID, List<PortableSpeakerCarrier>> portableCarriersByHost = new HashMap<UUID, List<PortableSpeakerCarrier>>();
        for (RegisteredAudioHost host : HOSTS.values()) {
            host.pairedHeadphoneCount.set(0);
        }

        for (int i = 0; i < players.size(); i++) {
            EntityPlayerMP p = players.get(i);
            if (p == null) {
                continue;
            }
            UUID pid = p.getUniqueID();
            playerById.put(pid, p);
            PlayerAudioSession session = getOrCreateSession(pid);
            session.localDirect = isLocalDirectPlayer(p);

            ItemStack activeHp = ItemHeadphones.findActiveHeadphones(p);
            UUID activeHostId = evaluatePlayerHeadphoneRange(
                pid,
                p,
                session,
                activeHp,
                p.dimension,
                p.posX,
                p.posY,
                p.posZ,
                maxHpRange);
            boolean headsetMic = false;
            if (activeHostId != null) {
                RegisteredAudioHost host = HOSTS.get(activeHostId);
                if (host != null) {
                    host.pairedHeadphoneCount.incrementAndGet();
                }
                if (ItemHeadphones.isActiveMicCaptureEligible(activeHp)) {
                    headsetMic = true;
                }
            }
            if (activeHostId != null) {
                playerActiveHpHost.put(pid, activeHostId);
                if (headsetMic) {
                    playerActiveHeadsetMic.put(pid, Boolean.TRUE);
                }
            }
            session.authorizedHeadsetHostUuid = activeHostId;
            session.authorizedHeadsetMic = false;
            session.authorizedRoomMic = false;

            List<ItemStack> activePortable = ItemPortableSpeaker.findActivePortableSpeakers(p);
            List<UUID> inRangePortableHosts = evaluatePlayerPortableSpeakerRanges(
                pid,
                p,
                session,
                activePortable,
                p.dimension,
                p.posX,
                p.posY,
                p.posZ,
                maxHpRange);
            if (!inRangePortableHosts.isEmpty()) {
                PortableSpeakerCarrier carrier = new PortableSpeakerCarrier(pid, p.dimension, p.posX, p.posY, p.posZ);
                for (int k = 0; k < inRangePortableHosts.size(); k++) {
                    UUID hostId = inRangePortableHosts.get(k);
                    List<PortableSpeakerCarrier> list = portableCarriersByHost.get(hostId);
                    if (list == null) {
                        list = new ArrayList<PortableSpeakerCarrier>(2);
                        portableCarriersByHost.put(hostId, list);
                    }
                    list.add(carrier);
                }
            }
        }

        // 3. Process Downlink Playback for each registered host (Direct SP + Encode-Once MP Fan-Out + DTX)
        for (RegisteredAudioHost host : HOSTS.values()) {
            if (host == null || host.channel.isClosed()) {
                continue;
            }
            tickHostPlayback(
                host,
                players,
                playerActiveHpHost,
                portableCarriersByHost.get(host.audioNodeUuid),
                playerById);
        }

        // 4. Determine capture authorization & send lightweight PacketAudioMicControl beacons
        Map<UUID, List<TileEntityMicrophone>> capturingHostMics = new HashMap<UUID, List<TileEntityMicrophone>>();
        for (RegisteredAudioHost host : HOSTS.values()) {
            if (host == null || host.channel.isClosed()) {
                continue;
            }
            boolean capturing = host.channel.isCaptureActive();
            SoundCardEnvironment sc = host.soundCard;
            List<TileEntityMicrophone> mics = (sc != null) ? sc.findReachableMicrophones() : null;
            if (mics != null) {
                List<TileEntityMicrophone> activeMics = null;
                for (int m = 0; m < mics.size(); m++) {
                    TileEntityMicrophone mic = mics.get(m);
                    boolean micActive = capturing && !mic.isMuted();
                    mic.setCapturingActive(micActive);
                    if (micActive) {
                        if (activeMics == null) {
                            activeMics = new ArrayList<TileEntityMicrophone>();
                        }
                        activeMics.add(mic);
                    }
                }
                if (activeMics != null && !activeMics.isEmpty()) {
                    capturingHostMics.put(host.audioNodeUuid, activeMics);
                }
            }
        }

        for (int i = 0; i < players.size(); i++) {
            EntityPlayerMP p = players.get(i);
            if (p == null) {
                continue;
            }
            UUID pid = p.getUniqueID();
            PlayerAudioSession session = getOrCreateSession(pid);
            byte ctrlFlags = 0;
            UUID beaconHost = null;

            UUID hpHostId = playerActiveHpHost.get(pid);
            if (hpHostId != null && Boolean.TRUE.equals(playerActiveHeadsetMic.get(pid))) {
                RegisteredAudioHost host = HOSTS.get(hpHostId);
                if (host != null && host.channel.isCaptureActive()) {
                    session.authorizedHeadsetMic = true;
                    ctrlFlags |= AudioPackets.CTRL_FLAG_HEADSET_CAPTURE;
                    beaconHost = hpHostId;
                }
            }

            if (session.roomMicArmed && !capturingHostMics.isEmpty()) {
                // Check if player is within range of any unmuted capturing standalone microphone
                for (Map.Entry<UUID, List<TileEntityMicrophone>> e : capturingHostMics.entrySet()) {
                    List<TileEntityMicrophone> mics = e.getValue();
                    for (int m = 0; m < mics.size(); m++) {
                        TileEntityMicrophone mic = mics.get(m);
                        if (mic.getWorldObj() == null || mic.getWorldObj().provider == null
                            || mic.getWorldObj().provider.dimensionId != p.dimension) {
                            continue;
                        }
                        double dist = distancePlayerEyeToBlock(p, mic.xCoord, mic.yCoord, mic.zCoord);
                        if (dist < mic.getMaxRange()) {
                            session.authorizedRoomMic = true;
                            ctrlFlags |= AudioPackets.CTRL_FLAG_ROOM_CAPTURE;
                            if (beaconHost == null) {
                                beaconHost = e.getKey();
                            }
                            break;
                        }
                    }
                    if (session.authorizedRoomMic) {
                        break;
                    }
                }
            }

            if (!session.authorizedHeadsetMic && !session.authorizedRoomMic) {
                session.clearUplinkBuffers();
            } else if (session.localDirect) {
                ctrlFlags |= AudioPackets.CTRL_FLAG_LOCAL_DIRECT;
            }

            sendMicControlIfNeeded(p, session, beaconHost, ctrlFlags);
        }

        // 5. Full-Duplex Server Capture Mixer: drain up to MAX_DRAIN_FRAMES_PER_TICK 20 ms frames per 50 ms tick
        //    (50 frames/sec across 20 TPS = 2..3 frames/tick) & mix into active capturing hosts.
        for (int frameIter = 0; frameIter < MAX_DRAIN_FRAMES_PER_TICK; frameIter++) {
            Map<UUID, short[]> playerFramesThisSlice = new HashMap<UUID, short[]>();
            for (int i = 0; i < players.size(); i++) {
                EntityPlayerMP p = players.get(i);
                if (p == null) {
                    continue;
                }
                UUID pid = p.getUniqueID();
                PlayerAudioSession session = SESSIONS.get(pid);
                if (session == null || (!session.authorizedHeadsetMic && !session.authorizedRoomMic)) {
                    continue;
                }
                short[] mono = new short[FRAME_SAMPLES];
                if (session.readUplinkMonoFrame(mono) == FRAME_SAMPLES) {
                    playerFramesThisSlice.put(pid, mono);
                }
            }
            if (playerFramesThisSlice.isEmpty()) {
                break;
            }
            for (RegisteredAudioHost host : HOSTS.values()) {
                if (host == null || host.channel.isClosed() || !host.channel.isCaptureActive()) {
                    continue;
                }
                List<CaptureContribution> contributions = new ArrayList<CaptureContribution>();
                // Pass 1: Bound active Headset Boom Mic contributors (1.0f clarity)
                for (Map.Entry<UUID, short[]> e : playerFramesThisSlice.entrySet()) {
                    UUID pid = e.getKey();
                    PlayerAudioSession s = SESSIONS.get(pid);
                    if (s != null && s.authorizedHeadsetMic
                        && host.audioNodeUuid.equals(s.authorizedHeadsetHostUuid)) {
                        contributions.add(new CaptureContribution(pid, e.getValue(), 1.0f, true));
                    }
                }
                // Pass 2: Nearby unmuted Standalone Microphones (3D cos^2 rolloff * gain)
                List<TileEntityMicrophone> mics = capturingHostMics.get(host.audioNodeUuid);
                if (mics != null) {
                    for (int m = 0; m < mics.size(); m++) {
                        TileEntityMicrophone mic = mics.get(m);
                        if (mic.getWorldObj() == null || mic.getWorldObj().provider == null) {
                            continue;
                        }
                        int micDim = mic.getWorldObj().provider.dimensionId;
                        for (Map.Entry<UUID, short[]> e : playerFramesThisSlice.entrySet()) {
                            UUID pid = e.getKey();
                            PlayerAudioSession s = SESSIONS.get(pid);
                            EntityPlayerMP mp = playerById.get(pid);
                            if (s == null || !s.authorizedRoomMic || mp == null || mp.dimension != micDim) {
                                continue;
                            }
                            double dist = distancePlayerEyeToBlock(mp, mic.xCoord, mic.yCoord, mic.zCoord);
                            float att = TileEntityMicrophone.computeDistanceAttenuation(dist, mic.getMaxRange());
                            float gain = att * mic.getGain();
                            if (gain > 0.001f) {
                                contributions.add(new CaptureContribution(pid, e.getValue(), gain, false));
                            }
                        }
                    }
                }
                if (!contributions.isEmpty()) {
                    int mixed = mixCaptureStreams(contributions, host.mixedCaptureMono);
                    if (mixed > 0) {
                        host.channel.pushCaptureFrames(host.mixedCaptureMono, 0, FRAME_SAMPLES, 1);
                    }
                }
            }
        }
    }

    private static void tickHostPlayback(RegisteredAudioHost host, List<EntityPlayerMP> players,
        Map<UUID, UUID> playerActiveHpHost, List<PortableSpeakerCarrier> portableCarriers,
        Map<UUID, EntityPlayerMP> playerById) {
        AudioHostChannel ch = host.channel;
        boolean playingNow = (ch.isPlaybackActive() && !ch.isPlaybackDtxIdle())
            || (ch.availablePlaybackFrames() > 0 && !ch.isPlaybackDtxIdle());
        SoundCardEnvironment sc = host.soundCard;
        List<TileEntitySpeaker> speakers = (sc != null) ? sc.findReachableSpeakers() : null;

        if (speakers != null) {
            for (int i = 0; i < speakers.size(); i++) {
                TileEntitySpeaker spk = speakers.get(i);
                spk.setPlayingActive(playingNow && !spk.isMuted());
            }
        }

        // Classify current listeners: local direct vs remote stereo (Headphones) vs remote mono (Speakers & Portable Speakers)
        List<EntityPlayerMP> remoteHpOpus = null;
        List<EntityPlayerMP> remoteHpAdpcm = null;
        List<SpeakerListenerTarget> remoteSpkOpus = null;
        List<SpeakerListenerTarget> remoteSpkAdpcm = null;
        List<LocalDirectTarget> localTargets = null;

        Set<UUID> currentRemoteHpIds = new HashSet<UUID>();
        Set<SpeakerListenKey> currentRemoteSpkKeys = new HashSet<SpeakerListenKey>();
        Set<PortableListenKey> currentRemotePortableKeys = new HashSet<PortableListenKey>();
        Set<UUID> currentLocalHpIds = new HashSet<UUID>();
        Set<SpeakerListenKey> currentLocalSpkKeys = new HashSet<SpeakerListenKey>();
        Set<PortableListenKey> currentLocalPortableKeys = new HashSet<PortableListenKey>();

        for (int i = 0; i < players.size(); i++) {
            EntityPlayerMP p = players.get(i);
            if (p == null) {
                continue;
            }
            UUID pid = p.getUniqueID();
            PlayerAudioSession s = getOrCreateSession(pid);
            UUID activeHpHost = playerActiveHpHost.get(pid);

            if (host.audioNodeUuid.equals(activeHpHost)) {
                if (s.localDirect) {
                    currentLocalHpIds.add(pid);
                    if (localTargets == null) {
                        localTargets = new ArrayList<LocalDirectTarget>();
                    }
                    localTargets
                        .add(new LocalDirectTarget(pid, p, AudioPackets.MODE_HEADPHONES, 0, 0, 0, 64.0f, 1.0f, (byte) 0));
                } else {
                    currentRemoteHpIds.add(pid);
                    if (s.opusCapable && NativeAudioBridge.isOpusAvailable()) {
                        if (remoteHpOpus == null) {
                            remoteHpOpus = new ArrayList<EntityPlayerMP>();
                        }
                        remoteHpOpus.add(p);
                    } else {
                        if (remoteHpAdpcm == null) {
                            remoteHpAdpcm = new ArrayList<EntityPlayerMP>();
                        }
                        remoteHpAdpcm.add(p);
                    }
                }
                continue; // Anti-Double-Echo: NEVER also send Speaker or Portable Speaker playback from this same host!
            }

            // Not listening via Headphones to this host -> check connected unmuted Speakers
            if (speakers != null && !shouldSuppressSpeakerForPlayer(host.audioNodeUuid, activeHpHost)) {
                for (int k = 0; k < speakers.size(); k++) {
                    TileEntitySpeaker spk = speakers.get(k);
                    if (spk.isMuted() || spk.getWorldObj() == null || spk.getWorldObj().provider == null
                        || spk.getWorldObj().provider.dimensionId != p.dimension) {
                        continue;
                    }
                    double maxHear = spk.getMaxRange() + 4.0D;
                    double dx = p.posX - (spk.xCoord + 0.5D);
                    double dy = p.posY - (spk.yCoord + 0.5D);
                    double dz = p.posZ - (spk.zCoord + 0.5D);
                    if ((dx * dx + dy * dy + dz * dz) > maxHear * maxHear) {
                        continue;
                    }
                    SpeakerListenKey spkKey = new SpeakerListenKey(pid, spk.xCoord, spk.yCoord, spk.zCoord);
                    if (s.localDirect) {
                        currentLocalSpkKeys.add(spkKey);
                        if (localTargets == null) {
                            localTargets = new ArrayList<LocalDirectTarget>();
                        }
                        localTargets.add(
                            new LocalDirectTarget(
                                pid,
                                p,
                                AudioPackets.MODE_SPEAKER,
                                spk.xCoord,
                                spk.yCoord,
                                spk.zCoord,
                                spk.getMaxRange(),
                                spk.getVolume(),
                                (byte) 0));
                    } else {
                        currentRemoteSpkKeys.add(spkKey);
                        SpeakerListenerTarget target = new SpeakerListenerTarget(
                            pid,
                            p,
                            AudioPackets.MODE_SPEAKER,
                            spk.xCoord,
                            spk.yCoord,
                            spk.zCoord,
                            spk.getMaxRange(),
                            spk.getVolume(),
                            (byte) 0);
                        if (s.opusCapable && NativeAudioBridge.isOpusAvailable()) {
                            if (remoteSpkOpus == null) {
                                remoteSpkOpus = new ArrayList<SpeakerListenerTarget>();
                            }
                            remoteSpkOpus.add(target);
                        } else {
                            if (remoteSpkAdpcm == null) {
                                remoteSpkAdpcm = new ArrayList<SpeakerListenerTarget>();
                            }
                            remoteSpkAdpcm.add(target);
                        }
                    }
                }
            }

            // Check hands-free Portable Speakers carried by this player or nearby players within 16 + 4 blocks
            if (portableCarriers != null && !portableCarriers.isEmpty()) {
                PortableBroadcastRecipient portable = resolvePortableSpeakerRecipientForListener(
                    host.audioNodeUuid,
                    pid,
                    activeHpHost,
                    p.dimension,
                    p.posX,
                    p.posY,
                    p.posZ,
                    portableCarriers);
                if (portable != null) {
                    byte extraFlags = portable.selfCarrier ? AudioPackets.STREAM_FLAG_PORTABLE_SELF : (byte) 0;
                    PortableListenKey pKey = new PortableListenKey(pid, portable.selfCarrier);
                    if (s.localDirect) {
                        currentLocalPortableKeys.add(pKey);
                        if (localTargets == null) {
                            localTargets = new ArrayList<LocalDirectTarget>();
                        }
                        localTargets.add(
                            new LocalDirectTarget(
                                pid,
                                p,
                                AudioPackets.MODE_PORTABLE_SPEAKER,
                                portable.x,
                                portable.y,
                                portable.z,
                                portable.maxRange,
                                portable.volume,
                                extraFlags));
                    } else {
                        currentRemotePortableKeys.add(pKey);
                        SpeakerListenerTarget target = new SpeakerListenerTarget(
                            pid,
                            p,
                            AudioPackets.MODE_PORTABLE_SPEAKER,
                            portable.x,
                            portable.y,
                            portable.z,
                            portable.maxRange,
                            portable.volume,
                            extraFlags);
                        if (s.opusCapable && NativeAudioBridge.isOpusAvailable()) {
                            if (remoteSpkOpus == null) {
                                remoteSpkOpus = new ArrayList<SpeakerListenerTarget>();
                            }
                            remoteSpkOpus.add(target);
                        } else {
                            if (remoteSpkAdpcm == null) {
                                remoteSpkAdpcm = new ArrayList<SpeakerListenerTarget>();
                            }
                            remoteSpkAdpcm.add(target);
                        }
                    }
                }
            }
        }

        dispatchHostPlayback(
            host,
            playingNow,
            localTargets,
            remoteHpOpus,
            remoteHpAdpcm,
            remoteSpkOpus,
            remoteSpkAdpcm,
            currentRemoteHpIds,
            currentRemoteSpkKeys,
            currentRemotePortableKeys,
            currentLocalHpIds,
            currentLocalSpkKeys,
            currentLocalPortableKeys,
            playerById);
    }

    /**
     * Package-private deterministic singleplayer local-listener playback tick helper for unit tests.
     * Executes the exact same production {@link #dispatchHostPlayback} pipeline without requiring a
     * running {@link MinecraftServer}.
     */
    static void tickHostPlaybackLocalForTest(RegisteredAudioHost host, UUID localPlayerUuid, byte mode, int x, int y,
        int z, float maxRange, float volume, boolean listenerPresent) {
        tickHostPlaybackLocalForTest(
            host,
            localPlayerUuid,
            mode,
            (byte) 0,
            x,
            y,
            z,
            maxRange,
            volume,
            listenerPresent);
    }

    static void tickHostPlaybackLocalForTest(RegisteredAudioHost host, UUID localPlayerUuid, byte mode, byte extraFlags,
        int x, int y, int z, float maxRange, float volume, boolean listenerPresent) {
        AudioHostChannel ch = host.channel;
        boolean playingNow = (ch.isPlaybackActive() && !ch.isPlaybackDtxIdle())
            || (ch.availablePlaybackFrames() > 0 && !ch.isPlaybackDtxIdle());
        List<LocalDirectTarget> localTargets = null;
        Set<UUID> currentLocalHpIds = new HashSet<UUID>();
        Set<SpeakerListenKey> currentLocalSpkKeys = new HashSet<SpeakerListenKey>();
        Set<PortableListenKey> currentLocalPortableKeys = new HashSet<PortableListenKey>();
        if (listenerPresent && localPlayerUuid != null) {
            localTargets = new ArrayList<LocalDirectTarget>(1);
            localTargets
                .add(new LocalDirectTarget(localPlayerUuid, null, mode, x, y, z, maxRange, volume, extraFlags));
            if (mode == AudioPackets.MODE_HEADPHONES) {
                currentLocalHpIds.add(localPlayerUuid);
            } else if (mode == AudioPackets.MODE_PORTABLE_SPEAKER) {
                boolean self = (extraFlags & AudioPackets.STREAM_FLAG_PORTABLE_SELF) != 0;
                currentLocalPortableKeys.add(new PortableListenKey(localPlayerUuid, self));
            } else {
                currentLocalSpkKeys.add(new SpeakerListenKey(localPlayerUuid, x, y, z));
            }
        }
        dispatchHostPlayback(
            host,
            playingNow,
            localTargets,
            null,
            null,
            null,
            null,
            new HashSet<UUID>(),
            new HashSet<SpeakerListenKey>(),
            new HashSet<PortableListenKey>(),
            currentLocalHpIds,
            currentLocalSpkKeys,
            currentLocalPortableKeys,
            new HashMap<UUID, EntityPlayerMP>());
    }

    /**
     * Package-private deterministic remote-listener playback tick helper for unit tests verifying
     * end-of-audio tail preservation and strict {@code SILENCE_END} ordering behind async encoding.
     */
    static void tickHostPlaybackRemoteSpeakerForTest(RegisteredAudioHost host, UUID remotePlayerUuid, int x, int y,
        int z, float maxRange, float volume, boolean useOpus) {
        AudioHostChannel ch = host.channel;
        boolean playingNow = (ch.isPlaybackActive() && !ch.isPlaybackDtxIdle())
            || (ch.availablePlaybackFrames() >= FRAME_SAMPLES && !ch.isPlaybackDtxIdle());
        List<SpeakerListenerTarget> spkList = new ArrayList<SpeakerListenerTarget>(1);
        spkList.add(
            new SpeakerListenerTarget(
                remotePlayerUuid,
                null,
                AudioPackets.MODE_SPEAKER,
                x,
                y,
                z,
                maxRange,
                volume,
                (byte) 0));
        Set<SpeakerListenKey> spkKeys = new HashSet<SpeakerListenKey>();
        spkKeys.add(new SpeakerListenKey(remotePlayerUuid, x, y, z));
        dispatchHostPlayback(
            host,
            playingNow,
            null,
            null,
            null,
            useOpus ? spkList : null,
            useOpus ? null : spkList,
            new HashSet<UUID>(),
            spkKeys,
            new HashSet<PortableListenKey>(),
            new HashSet<UUID>(),
            new HashSet<SpeakerListenKey>(),
            new HashSet<PortableListenKey>(),
            new HashMap<UUID, EntityPlayerMP>());
    }

    private static void dispatchHostPlayback(RegisteredAudioHost host, boolean playingNow,
        List<LocalDirectTarget> localTargets, List<EntityPlayerMP> remoteHpOpus, List<EntityPlayerMP> remoteHpAdpcm,
        List<SpeakerListenerTarget> remoteSpkOpus, List<SpeakerListenerTarget> remoteSpkAdpcm,
        Set<UUID> currentRemoteHpIds, Set<SpeakerListenKey> currentRemoteSpkKeys,
        Set<PortableListenKey> currentRemotePortableKeys, Set<UUID> currentLocalHpIds,
        Set<SpeakerListenKey> currentLocalSpkKeys, Set<PortableListenKey> currentLocalPortableKeys,
        Map<UUID, EntityPlayerMP> playerById) {
        AudioHostChannel ch = host.channel;

        // Notify any listener who just left range / unequipped / powered off to hard-stop immediately (<= 50 ms)
        sendSilenceToDepartedHeadphones(host, host.activeRemoteHeadphoneListeners, currentRemoteHpIds, playerById);
        sendSilenceToDepartedSpeakers(host, host.activeRemoteSpeakerListeners, currentRemoteSpkKeys, playerById);
        sendSilenceToDepartedPortables(host, host.activeRemotePortableListeners, currentRemotePortableKeys, playerById);
        sendSilenceToDepartedHeadphones(host, host.activeLocalHeadphoneListeners, currentLocalHpIds, playerById);
        sendSilenceToDepartedSpeakers(host, host.activeLocalSpeakerListeners, currentLocalSpkKeys, playerById);
        sendSilenceToDepartedPortables(host, host.activeLocalPortableListeners, currentLocalPortableKeys, playerById);

        boolean needRemoteHpOpus = (remoteHpOpus != null && !remoteHpOpus.isEmpty());
        boolean needRemoteHpAdpcm = (remoteHpAdpcm != null && !remoteHpAdpcm.isEmpty());
        boolean needRemoteSpkOpus = (remoteSpkOpus != null && !remoteSpkOpus.isEmpty());
        boolean needRemoteSpkAdpcm = (remoteSpkAdpcm != null && !remoteSpkAdpcm.isEmpty());
        boolean anyRemote = needRemoteHpOpus || needRemoteHpAdpcm || needRemoteSpkOpus || needRemoteSpkAdpcm;

        // Drain 20 ms frames from the host channel so ring stays fresh even if only local or DTX idle
        int drained = 0;
        while (drained < MAX_DRAIN_FRAMES_PER_TICK && ch.availablePlaybackFrames() >= FRAME_SAMPLES) {
            int got = ch.readPlaybackFrames(host.drainedStereo[drained], 0, FRAME_SAMPLES);
            if (got < FRAME_SAMPLES) {
                break;
            }
            host.drainedFrameCounts[drained] = got;
            drained++;
        }
        // Flush any final < 960-frame partial tail (smooth 2 ms cosine fade-out before zero-pad) once stream stops or times out
        if (drained < MAX_DRAIN_FRAMES_PER_TICK && ch.availablePlaybackFrames() > 0
            && ch.availablePlaybackFrames() < FRAME_SAMPLES
            && (!ch.isPlaybackActive() || ch.isPlaybackWriteTimedOut())) {
            int got = ch.readPlaybackFrames(host.drainedStereo[drained], 0, FRAME_SAMPLES);
            if (got > 0) {
                applyPartialTailFadeOutStereo(host.drainedStereo[drained], got);
                Arrays.fill(host.drainedStereo[drained], got * 2, FRAME_SAMPLES * 2, (short) 0);
                host.drainedFrameCounts[drained] = got;
                drained++;
            }
        }

        // Attach zero-copy local downlink ring buffer atomically under playbackWriteLock whenever ANY
        // local direct listener exists (even before playingNow flips true!), backfilling any
        // pre-attach drained frames so 0 ms of startup audio is ever dropped in the gap.
        boolean hasLocalListeners = (localTargets != null && !localTargets.isEmpty());
        if (hasLocalListeners && !host.localDownlinkAttached) {
            ch.attachLocalDownlinkWithBackfill(
                host.audioNodeUuid,
                host.drainedStereo,
                host.drainedFrameCounts,
                drained,
                playingNow,
                !anyRemote);
            host.localDownlinkAttached = true;
        } else if (!hasLocalListeners && host.localDownlinkAttached) {
            ch.detachLocalDownlink(host.audioNodeUuid);
            AudioDirectRingBuffer localRing = AudioLocalBridge.getDownlink(host.audioNodeUuid);
            if (localRing != null) {
                localRing.clear();
            }
            host.localDownlinkAttached = false;
        }

        if (hasLocalListeners && playingNow) {
            int epoch = host.streamEpoch.get();
            for (int i = 0; i < localTargets.size(); i++) {
                LocalDirectTarget lt = localTargets.get(i);
                sendPacketToPlayer(
                    lt.playerUuid,
                    lt.player,
                    new PacketAudioStream(
                        host.audioNodeUuid,
                        lt.mode,
                        lt.x,
                        lt.y,
                        lt.z,
                        lt.maxRange,
                        lt.volume,
                        epoch,
                        0,
                        AudioPackets.CODEC_PCM,
                        (byte) (lt.mode == AudioPackets.MODE_HEADPHONES ? 2 : 1),
                        AudioHostChannel.CANONICAL_SAMPLE_RATE,
                        (byte) (AudioPackets.STREAM_FLAG_LOCAL_DIRECT | lt.extraFlags),
                        null));
            }
            host.wasStreamingAudio = true;
        }

        if (drained > 0) {
            host.wasStreamingAudio = true;
            if (anyRemote) {
                // Offload Encode-Once Fan-Out across batched 40 ms (2 x 20 ms) packets onto AudioStreamExecutor
                // with strict per-host serial ordering so the Minecraft server main thread never stalls on Opus/ADPCM.
                final int epoch = host.streamEpoch.get();
                final int numBatches = (drained + BATCH_FRAMES_PER_PACKET - 1) / BATCH_FRAMES_PER_PACKET;
                final int[] batchSeqs = new int[numBatches];
                for (int b = 0; b < numBatches; b++) {
                    batchSeqs[b] = host.playbackSeq.incrementAndGet();
                }
                final short[][] pcmSnapshot = new short[drained][];
                for (int i = 0; i < drained; i++) {
                    pcmSnapshot[i] = Arrays.copyOf(host.drainedStereo[i], FRAME_SAMPLES * 2);
                }
                final int drainedCount = drained;
                final boolean reqHpOpus = needRemoteHpOpus;
                final boolean reqHpAdpcm = needRemoteHpAdpcm;
                final boolean reqSpkOpus = needRemoteSpkOpus;
                final boolean reqSpkAdpcm = needRemoteSpkAdpcm;
                final List<EntityPlayerMP> snapHpOpus = reqHpOpus ? new ArrayList<EntityPlayerMP>(remoteHpOpus) : null;
                final List<EntityPlayerMP> snapHpAdpcm = reqHpAdpcm ? new ArrayList<EntityPlayerMP>(remoteHpAdpcm)
                    : null;
                final List<SpeakerListenerTarget> snapSpkOpus = reqSpkOpus
                    ? new ArrayList<SpeakerListenerTarget>(remoteSpkOpus)
                    : null;
                final List<SpeakerListenerTarget> snapSpkAdpcm = reqSpkAdpcm
                    ? new ArrayList<SpeakerListenerTarget>(remoteSpkAdpcm)
                    : null;

                host.enqueueEncodeTask(new Runnable() {

                    @Override
                    public void run() {
                        if (host.closed) {
                            return;
                        }
                        int batchIdx = 0;
                        for (int start = 0; start < drainedCount; start += BATCH_FRAMES_PER_PACKET) {
                            if (host.closed) {
                                return;
                            }
                            int batchCount = Math.min(BATCH_FRAMES_PER_PACKET, drainedCount - start);
                            AudioStreamExecutor.EncodedHostFrame[] encFrames = new AudioStreamExecutor.EncodedHostFrame[batchCount];
                            boolean stOpusAllOk = reqHpOpus;
                            boolean mnOpusAllOk = reqSpkOpus;

                            for (int b = 0; b < batchCount; b++) {
                                AudioStreamExecutor.EncodedHostFrame enc = host.encoderCtx.encodeOnce(
                                    pcmSnapshot[start + b],
                                    reqHpOpus,
                                    reqSpkOpus,
                                    reqHpAdpcm,
                                    reqSpkAdpcm);
                                encFrames[b] = enc;
                                if (stOpusAllOk && enc.stereoOpus == null) {
                                    stOpusAllOk = false;
                                }
                                if (mnOpusAllOk && enc.monoOpus == null) {
                                    mnOpusAllOk = false;
                                }
                            }

                            byte[][] stOpusBatch = null;
                            byte stOpusCodec = AudioPackets.CODEC_OPUS;
                            if (reqHpOpus) {
                                stOpusBatch = new byte[batchCount][];
                                stOpusCodec = stOpusAllOk ? AudioPackets.CODEC_OPUS : AudioPackets.CODEC_ADPCM;
                                for (int b = 0; b < batchCount; b++) {
                                    byte[] bytes = stOpusAllOk ? encFrames[b].stereoOpus : encFrames[b].stereoAdpcm;
                                    if (bytes == null && !stOpusAllOk) {
                                        byte[] fb = new byte[ImaAdpcmCodec.STEREO_FRAME_BYTES];
                                        int n = ImaAdpcmCodec
                                            .encodeFrame(pcmSnapshot[start + b], 0, FRAME_SAMPLES, 2, fb, 0);
                                        bytes = (n > 0) ? Arrays.copyOf(fb, n) : null;
                                    }
                                    stOpusBatch[b] = bytes;
                                }
                            }

                            byte[][] stAdpcmBatch = reqHpAdpcm ? new byte[batchCount][] : null;
                            if (stAdpcmBatch != null) {
                                for (int b = 0; b < batchCount; b++) {
                                    stAdpcmBatch[b] = encFrames[b].stereoAdpcm;
                                }
                            }

                            byte[][] mnOpusBatch = null;
                            byte mnOpusCodec = AudioPackets.CODEC_OPUS;
                            if (reqSpkOpus) {
                                mnOpusBatch = new byte[batchCount][];
                                mnOpusCodec = mnOpusAllOk ? AudioPackets.CODEC_OPUS : AudioPackets.CODEC_ADPCM;
                                for (int b = 0; b < batchCount; b++) {
                                    byte[] bytes = mnOpusAllOk ? encFrames[b].monoOpus : encFrames[b].monoAdpcm;
                                    if (bytes == null && !mnOpusAllOk) {
                                        short[] monoTmp = new short[FRAME_SAMPLES];
                                        AudioStreamExecutor
                                            .downmixStereoToMono(pcmSnapshot[start + b], 0, monoTmp, 0, FRAME_SAMPLES);
                                        byte[] fb = new byte[ImaAdpcmCodec.MONO_FRAME_BYTES];
                                        int n = ImaAdpcmCodec.encodeFrame(monoTmp, 0, FRAME_SAMPLES, 1, fb, 0);
                                        bytes = (n > 0) ? Arrays.copyOf(fb, n) : null;
                                    }
                                    mnOpusBatch[b] = bytes;
                                }
                            }

                            byte[][] mnAdpcmBatch = reqSpkAdpcm ? new byte[batchCount][] : null;
                            if (mnAdpcmBatch != null) {
                                for (int b = 0; b < batchCount; b++) {
                                    mnAdpcmBatch[b] = encFrames[b].monoAdpcm;
                                }
                            }

                            int seq = batchSeqs[batchIdx++];

                            if (reqHpOpus) {
                                PacketAudioStream pkt = new PacketAudioStream(
                                    host.audioNodeUuid,
                                    AudioPackets.MODE_HEADPHONES,
                                    0,
                                    0,
                                    0,
                                    64.0f,
                                    1.0f,
                                    epoch,
                                    seq,
                                    stOpusCodec,
                                    (byte) 2,
                                    AudioHostChannel.CANONICAL_SAMPLE_RATE,
                                    (byte) 0,
                                    stOpusBatch);
                                for (int i = 0; i < snapHpOpus.size(); i++) {
                                    EntityPlayerMP mp = snapHpOpus.get(i);
                                    sendPacketToPlayer(mp != null ? mp.getUniqueID() : null, mp, pkt);
                                }
                            }
                            if (reqHpAdpcm) {
                                PacketAudioStream pkt = new PacketAudioStream(
                                    host.audioNodeUuid,
                                    AudioPackets.MODE_HEADPHONES,
                                    0,
                                    0,
                                    0,
                                    64.0f,
                                    1.0f,
                                    epoch,
                                    seq,
                                    AudioPackets.CODEC_ADPCM,
                                    (byte) 2,
                                    AudioHostChannel.CANONICAL_SAMPLE_RATE,
                                    (byte) 0,
                                    stAdpcmBatch);
                                for (int i = 0; i < snapHpAdpcm.size(); i++) {
                                    EntityPlayerMP mp = snapHpAdpcm.get(i);
                                    sendPacketToPlayer(mp != null ? mp.getUniqueID() : null, mp, pkt);
                                }
                            }
                            if (reqSpkOpus) {
                                for (int i = 0; i < snapSpkOpus.size(); i++) {
                                    SpeakerListenerTarget t = snapSpkOpus.get(i);
                                    sendPacketToPlayer(
                                        t.playerUuid,
                                        t.player,
                                        new PacketAudioStream(
                                            host.audioNodeUuid,
                                            t.mode,
                                            t.x,
                                            t.y,
                                            t.z,
                                            t.maxRange,
                                            t.volume,
                                            epoch,
                                            seq,
                                            mnOpusCodec,
                                            (byte) 1,
                                            AudioHostChannel.CANONICAL_SAMPLE_RATE,
                                            t.extraFlags,
                                            mnOpusBatch));
                                }
                            }
                            if (reqSpkAdpcm) {
                                for (int i = 0; i < snapSpkAdpcm.size(); i++) {
                                    SpeakerListenerTarget t = snapSpkAdpcm.get(i);
                                    sendPacketToPlayer(
                                        t.playerUuid,
                                        t.player,
                                        new PacketAudioStream(
                                            host.audioNodeUuid,
                                            t.mode,
                                            t.x,
                                            t.y,
                                            t.z,
                                            t.maxRange,
                                            t.volume,
                                            epoch,
                                            seq,
                                            AudioPackets.CODEC_ADPCM,
                                            (byte) 1,
                                            AudioHostChannel.CANONICAL_SAMPLE_RATE,
                                            t.extraFlags,
                                            mnAdpcmBatch));
                                }
                            }
                        }
                    }
                });
            }
        }

        if (!playingNow && host.wasStreamingAudio) {
            host.wasStreamingAudio = false;
            // Emit ONE graceful DTX STREAM_FLAG_SILENCE_END (NO HARD_STOP), then 0 B/s idle.
            // Remote SILENCE_END MUST run through the same per-host serial encodeQueue so it NEVER
            // overtakes in-flight async Opus/ADPCM tail packets and truncates the end of audio!
            final int silenceEpoch = host.streamEpoch.get();
            final int silenceSeq = host.playbackSeq.incrementAndGet();
            if (anyRemote) {
                final List<EntityPlayerMP> snapHpOpus = needRemoteHpOpus ? new ArrayList<EntityPlayerMP>(remoteHpOpus)
                    : null;
                final List<EntityPlayerMP> snapHpAdpcm = needRemoteHpAdpcm
                    ? new ArrayList<EntityPlayerMP>(remoteHpAdpcm)
                    : null;
                final List<SpeakerListenerTarget> snapSpkOpus = needRemoteSpkOpus
                    ? new ArrayList<SpeakerListenerTarget>(remoteSpkOpus)
                    : null;
                final List<SpeakerListenerTarget> snapSpkAdpcm = needRemoteSpkAdpcm
                    ? new ArrayList<SpeakerListenerTarget>(remoteSpkAdpcm)
                    : null;
                host.enqueueEncodeTask(new Runnable() {

                    @Override
                    public void run() {
                        if (host.closed) {
                            return;
                        }
                        if (snapHpOpus != null) {
                            sendSilencePacket(
                                snapHpOpus,
                                host.audioNodeUuid,
                                AudioPackets.MODE_HEADPHONES,
                                0,
                                0,
                                0,
                                64f,
                                1f,
                                silenceEpoch,
                                silenceSeq);
                        }
                        if (snapHpAdpcm != null) {
                            sendSilencePacket(
                                snapHpAdpcm,
                                host.audioNodeUuid,
                                AudioPackets.MODE_HEADPHONES,
                                0,
                                0,
                                0,
                                64f,
                                1f,
                                silenceEpoch,
                                silenceSeq);
                        }
                        if (snapSpkOpus != null) {
                            sendSilencePacketSpeakers(snapSpkOpus, host.audioNodeUuid, silenceEpoch, silenceSeq);
                        }
                        if (snapSpkAdpcm != null) {
                            sendSilencePacketSpeakers(snapSpkAdpcm, host.audioNodeUuid, silenceEpoch, silenceSeq);
                        }
                    }
                });
            }
            if (localTargets != null) {
                for (int i = 0; i < localTargets.size(); i++) {
                    LocalDirectTarget lt = localTargets.get(i);
                    sendPacketToPlayer(
                        lt.playerUuid,
                        lt.player,
                        new PacketAudioStream(
                            host.audioNodeUuid,
                            lt.mode,
                            lt.x,
                            lt.y,
                            lt.z,
                            lt.maxRange,
                            lt.volume,
                            silenceEpoch,
                            silenceSeq,
                            AudioPackets.CODEC_PCM,
                            (byte) (lt.mode == AudioPackets.MODE_HEADPHONES ? 2 : 1),
                            AudioHostChannel.CANONICAL_SAMPLE_RATE,
                            (byte) (AudioPackets.STREAM_FLAG_LOCAL_DIRECT | AudioPackets.STREAM_FLAG_SILENCE_END
                                | lt.extraFlags),
                            null));
                }
            }
        }
    }

    /**
     * Applies a smooth 2 ms (96-sample) half-cosine fade-out ramp to the end of a partial
     * {@code < 960}-frame stereo tail right before zero-padding so stop/timeout flushes never click.
     */
    private static void applyPartialTailFadeOutStereo(short[] stereo, int validFrames) {
        if (stereo == null || validFrames <= 0) {
            return;
        }
        int fadeFrames = Math.min(PARTIAL_TAIL_FADE_OUT_FRAMES, validFrames);
        int startFrame = validFrames - fadeFrames;
        for (int i = 0; i < fadeFrames; i++) {
            double gain = 0.5 * (1.0 + Math.cos(Math.PI * (double) (i + 1) / (double) fadeFrames));
            int base = (startFrame + i) * 2;
            stereo[base] = (short) Math.round(stereo[base] * gain);
            stereo[base + 1] = (short) Math.round(stereo[base + 1] * gain);
        }
    }

    private static void sendWildcardSilenceForRemovedHost(UUID removedHostUuid, List<EntityPlayerMP> players) {
        byte hardStopFlags = (byte) (AudioPackets.STREAM_FLAG_SILENCE_END | AudioPackets.STREAM_FLAG_HARD_STOP);
        PacketAudioStream hpSilence = new PacketAudioStream(
            removedHostUuid,
            AudioPackets.MODE_HEADPHONES,
            0,
            0,
            0,
            0.0f,
            0.0f,
            0,
            0,
            AudioPackets.CODEC_PCM,
            (byte) 2,
            AudioHostChannel.CANONICAL_SAMPLE_RATE,
            hardStopFlags,
            null);
        PacketAudioStream spkSilence = new PacketAudioStream(
            removedHostUuid,
            AudioPackets.MODE_SPEAKER,
            0,
            0,
            0,
            0.0f,
            0.0f,
            0,
            0,
            AudioPackets.CODEC_PCM,
            (byte) 1,
            AudioHostChannel.CANONICAL_SAMPLE_RATE,
            hardStopFlags,
            null);
        for (int i = 0; i < players.size(); i++) {
            EntityPlayerMP mp = players.get(i);
            if (mp == null) {
                continue;
            }
            sendPacketToPlayer(mp.getUniqueID(), mp, hpSilence);
            sendPacketToPlayer(mp.getUniqueID(), mp, spkSilence);
        }
    }

    private static void sendSilenceToDepartedHeadphones(RegisteredAudioHost host, Set<UUID> prevSet, Set<UUID> curSet,
        Map<UUID, EntityPlayerMP> playerById) {
        if (!prevSet.isEmpty()) {
            int epoch = host.streamEpoch.get();
            int seq = host.playbackSeq.get();
            byte hardStopFlags = (byte) (AudioPackets.STREAM_FLAG_SILENCE_END | AudioPackets.STREAM_FLAG_HARD_STOP);
            for (UUID oldId : prevSet) {
                if (!curSet.contains(oldId)) {
                    EntityPlayerMP mp = playerById.get(oldId);
                    if (mp != null || testPacketSink != null) {
                        sendPacketToPlayer(
                            oldId,
                            mp,
                            new PacketAudioStream(
                                host.audioNodeUuid,
                                AudioPackets.MODE_HEADPHONES,
                                0,
                                0,
                                0,
                                0.0f,
                                0.0f,
                                epoch,
                                seq,
                                AudioPackets.CODEC_PCM,
                                (byte) 2,
                                AudioHostChannel.CANONICAL_SAMPLE_RATE,
                                hardStopFlags,
                                null));
                    }
                }
            }
        }
        prevSet.clear();
        prevSet.addAll(curSet);
    }

    private static void sendSilenceToDepartedSpeakers(RegisteredAudioHost host, Set<SpeakerListenKey> prevSet,
        Set<SpeakerListenKey> curSet, Map<UUID, EntityPlayerMP> playerById) {
        if (!prevSet.isEmpty()) {
            int epoch = host.streamEpoch.get();
            int seq = host.playbackSeq.get();
            byte hardStopFlags = (byte) (AudioPackets.STREAM_FLAG_SILENCE_END | AudioPackets.STREAM_FLAG_HARD_STOP);
            for (SpeakerListenKey oldKey : prevSet) {
                if (!curSet.contains(oldKey)) {
                    EntityPlayerMP mp = playerById.get(oldKey.playerUuid);
                    if (mp != null || testPacketSink != null) {
                        sendPacketToPlayer(
                            oldKey.playerUuid,
                            mp,
                            new PacketAudioStream(
                                host.audioNodeUuid,
                                AudioPackets.MODE_SPEAKER,
                                oldKey.x,
                                oldKey.y,
                                oldKey.z,
                                1.0f,
                                0.0f,
                                epoch,
                                seq,
                                AudioPackets.CODEC_PCM,
                                (byte) 1,
                                AudioHostChannel.CANONICAL_SAMPLE_RATE,
                                hardStopFlags,
                                null));
                    }
                }
            }
        }
        prevSet.clear();
        prevSet.addAll(curSet);
    }

    private static void sendSilenceToDepartedPortables(RegisteredAudioHost host, Set<PortableListenKey> prevSet,
        Set<PortableListenKey> curSet, Map<UUID, EntityPlayerMP> playerById) {
        if (!prevSet.isEmpty()) {
            int epoch = host.streamEpoch.get();
            int seq = host.playbackSeq.get();
            for (PortableListenKey oldKey : prevSet) {
                if (!curSet.contains(oldKey)) {
                    EntityPlayerMP mp = playerById.get(oldKey.playerUuid);
                    if (mp != null || testPacketSink != null) {
                        byte hardStopFlags = (byte) (AudioPackets.STREAM_FLAG_SILENCE_END
                            | AudioPackets.STREAM_FLAG_HARD_STOP
                            | (oldKey.selfCarrier ? AudioPackets.STREAM_FLAG_PORTABLE_SELF : 0));
                        sendPacketToPlayer(
                            oldKey.playerUuid,
                            mp,
                            new PacketAudioStream(
                                host.audioNodeUuid,
                                AudioPackets.MODE_PORTABLE_SPEAKER,
                                0,
                                0,
                                0,
                                1.0f,
                                0.0f,
                                epoch,
                                seq,
                                AudioPackets.CODEC_PCM,
                                (byte) 1,
                                AudioHostChannel.CANONICAL_SAMPLE_RATE,
                                hardStopFlags,
                                null));
                    }
                }
            }
        }
        prevSet.clear();
        prevSet.addAll(curSet);
    }

    private static void sendSilencePacket(List<EntityPlayerMP> targets, UUID hostUuid, byte mode, int x, int y, int z,
        float range, float vol, int epoch, int seq) {
        PacketAudioStream pkt = new PacketAudioStream(
            hostUuid,
            mode,
            x,
            y,
            z,
            range,
            vol,
            epoch,
            seq,
            AudioPackets.CODEC_PCM,
            (byte) 2,
            AudioHostChannel.CANONICAL_SAMPLE_RATE,
            AudioPackets.STREAM_FLAG_SILENCE_END,
            null);
        for (int i = 0; i < targets.size(); i++) {
            EntityPlayerMP mp = targets.get(i);
            sendPacketToPlayer(mp != null ? mp.getUniqueID() : null, mp, pkt);
        }
    }

    private static void sendSilencePacketSpeakers(List<SpeakerListenerTarget> targets, UUID hostUuid, int epoch,
        int seq) {
        for (int i = 0; i < targets.size(); i++) {
            SpeakerListenerTarget t = targets.get(i);
            sendPacketToPlayer(
                t.playerUuid,
                t.player,
                new PacketAudioStream(
                    hostUuid,
                    t.mode,
                    t.x,
                    t.y,
                    t.z,
                    t.maxRange,
                    t.volume,
                    epoch,
                    seq,
                    AudioPackets.CODEC_PCM,
                    (byte) 1,
                    AudioHostChannel.CANONICAL_SAMPLE_RATE,
                    (byte) (AudioPackets.STREAM_FLAG_SILENCE_END | t.extraFlags),
                    null));
        }
    }

    private static void sendMicControlIfNeeded(EntityPlayerMP player, PlayerAudioSession session, UUID hostUuid,
        byte flags) {
        boolean changed = (flags != session.lastControlFlags)
            || (hostUuid == null ? session.lastControlHost != null : !hostUuid.equals(session.lastControlHost));
        session.controlHeartbeatTicks++;
        if (changed || (flags != 0 && session.controlHeartbeatTicks >= 10)) {
            session.lastControlFlags = flags;
            session.lastControlHost = hostUuid;
            session.controlHeartbeatTicks = 0;
            byte prefCodec = (session.opusCapable && NativeAudioBridge.isOpusAvailable()) ? AudioPackets.CODEC_OPUS
                : AudioPackets.CODEC_ADPCM;
            AudioPackets.getChannel()
                .sendTo(
                    new PacketAudioMicControl(hostUuid, flags, prefCodec, OcRiscVConfig.getAudioOpusMonoBitrateBps()),
                    player);
        }
    }

    private static double distancePlayerEyeToBlock(EntityPlayerMP player, int bx, int by, int bz) {
        double dx = player.posX - (bx + 0.5D);
        double dy = (player.posY + player.getEyeHeight()) - (by + 0.5D);
        double dz = player.posZ - (bz + 0.5D);
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    private static final class SpeakerListenKey {

        final UUID playerUuid;
        final int x;
        final int y;
        final int z;

        SpeakerListenKey(UUID playerUuid, int x, int y, int z) {
            this.playerUuid = playerUuid;
            this.x = x;
            this.y = y;
            this.z = z;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof SpeakerListenKey)) {
                return false;
            }
            SpeakerListenKey that = (SpeakerListenKey) o;
            return x == that.x && y == that.y && z == that.z && playerUuid.equals(that.playerUuid);
        }

        @Override
        public int hashCode() {
            int h = playerUuid.hashCode();
            h = 31 * h + x;
            h = 31 * h + y;
            h = 31 * h + z;
            return h;
        }
    }

    private static final class PortableListenKey {

        final UUID playerUuid;
        final boolean selfCarrier;

        PortableListenKey(UUID playerUuid, boolean selfCarrier) {
            this.playerUuid = playerUuid;
            this.selfCarrier = selfCarrier;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof PortableListenKey)) {
                return false;
            }
            PortableListenKey that = (PortableListenKey) o;
            return selfCarrier == that.selfCarrier && playerUuid.equals(that.playerUuid);
        }

        @Override
        public int hashCode() {
            return 31 * playerUuid.hashCode() + (selfCarrier ? 1 : 0);
        }
    }

    private static final class SpeakerListenerTarget {

        final UUID playerUuid;
        final EntityPlayerMP player;
        final byte mode;
        final int x;
        final int y;
        final int z;
        final float maxRange;
        final float volume;
        final byte extraFlags;

        SpeakerListenerTarget(UUID playerUuid, EntityPlayerMP player, byte mode, int x, int y, int z, float maxRange,
            float volume, byte extraFlags) {
            this.playerUuid = playerUuid;
            this.player = player;
            this.mode = mode;
            this.x = x;
            this.y = y;
            this.z = z;
            this.maxRange = maxRange;
            this.volume = volume;
            this.extraFlags = extraFlags;
        }
    }

    private static final class LocalDirectTarget {

        final UUID playerUuid;
        final EntityPlayerMP player;
        final byte mode;
        final int x;
        final int y;
        final int z;
        final float maxRange;
        final float volume;
        final byte extraFlags;

        LocalDirectTarget(UUID playerUuid, EntityPlayerMP player, byte mode, int x, int y, int z, float maxRange,
            float volume, byte extraFlags) {
            this.playerUuid = playerUuid;
            this.player = player;
            this.mode = mode;
            this.x = x;
            this.y = y;
            this.z = z;
            this.maxRange = maxRange;
            this.volume = volume;
            this.extraFlags = extraFlags;
        }
    }
}
