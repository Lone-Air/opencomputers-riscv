package com.ocriscv.audio.client;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.locks.LockSupport;

import net.minecraft.client.Minecraft;
import net.minecraft.client.audio.SoundCategory;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraftforge.client.event.sound.SoundLoadEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.world.WorldEvent;

import org.lwjgl.BufferUtils;
import org.lwjgl.openal.AL;
import org.lwjgl.openal.AL10;
import org.lwjgl.openal.ALC10;
import org.lwjgl.openal.ALCcontext;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.OcRiscVMod;
import com.ocriscv.audio.AudioDirectRingBuffer;
import com.ocriscv.audio.AudioHostChannel;
import com.ocriscv.audio.AudioLocalBridge;
import com.ocriscv.audio.AudioPackets;
import com.ocriscv.audio.ImaAdpcmCodec;
import com.ocriscv.audio.ItemHeadphones;
import com.ocriscv.audio.NativeAudioBridge;
import com.ocriscv.audio.PacketAudioStream;

import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.network.FMLNetworkEvent;
import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Strictly client-side OpenAL playback engine for MC 1.7.10 (LWJGL 2 / lwjgl3ify + Paulscode).
 *
 * <p>
 * Solves all MC 1.7.10 OpenAL / Paulscode pitfalls:
 * <ul>
 * <li><b>F3+S Context-Reload Safety:</b> Verifies {@link AL#isCreated()} and
 * {@code ALC10.alcGetCurrentContext().equals(stream.boundContext)} on every pump tick; on
 * {@link SoundLoadEvent} or context mismatch, drops stale source/buffer IDs WITHOUT calling
 * {@code alDeleteSources}/{@code alDeleteBuffers} on the new context.</li>
 * <li><b>Master Volume Double-Scaling Fix:</b> Scales source {@code AL_GAIN} by
 * {@link SoundCategory#BLOCKS} (Speaker) or {@link SoundCategory#RECORDS} (Headphones) times
 * block/item volume, hard-muting when {@link SoundCategory#MASTER} {@code <= 0.0f}.</li>
 * <li><b>3D Speaker Spatialization:</b> Downmixes to {@code AL_FORMAT_MONO16}, sets
 * {@code AL_SOURCE_RELATIVE = AL_FALSE}, {@code AL_POSITION = (x+0.5, y+0.5, z+0.5)}, and
 * {@code AL_ROLLOFF_FACTOR = 0.0f} with smooth {@code (1 - t)^2} Java distance attenuation.</li>
 * <li><b>Headphones / Headset:</b> Full {@code AL_FORMAT_STEREO16},
 * {@code AL_SOURCE_RELATIVE = AL_TRUE}, {@code AL_POSITION = (0, 0, 0)}.</li>
 * <li><b>Source Pool Cap:</b> Dedicated 8 ms daemon pump thread, 16 queued 20 ms buffers per
 * stream, capped at 12 total OpenAL sources (slot 0 reserved for Headphones, up to 11 nearest
 * Speakers) so Paulscode never starves.</li>
 * </ul>
 */
@SideOnly(Side.CLIENT)
public final class AudioClientEngine {

    public static final int MAX_OPENAL_SOURCES = 12;
    public static final int MAX_SPEAKER_SOURCES = MAX_OPENAL_SOURCES - 1; // 11 (slot 0 reserved for Headphones)
    public static final int BUFFERS_PER_STREAM = 16;
    public static final int FRAME_SAMPLES = AudioHostChannel.PACKET_FRAME_SAMPLES; // 960 (20 ms @ 48 kHz)
    public static final float SPEAKER_REF_DIST = 2.0f;

    private static final long PUMP_INTERVAL_NANOS = 8_000_000L; // 8 ms
    private static final long STREAM_IDLE_TIMEOUT_NANOS = 750_000_000L; // 750 ms
    private static final int PREBUFFER_FRAMES_LOCAL = 2; // 40 ms
    private static final int PREBUFFER_FRAMES_REMOTE = 3; // 60 ms
    private static final int MAX_QUEUED_BUFFERS = 10; // 200 ms adaptive overrun cap

    private static final Object AL_LOCK = new Object();
    private static final ConcurrentHashMap<String, ClientStream> STREAMS = new ConcurrentHashMap<String, ClientStream>();
    private static final ConcurrentLinkedQueue<ClientStream> DISPOSE_QUEUE = new ConcurrentLinkedQueue<ClientStream>();
    private static volatile boolean registered;
    private static volatile boolean running;
    private static volatile int contextReloadEpoch;
    private static Thread pumpThread;

    private AudioClientEngine() {}

    /**
     * Computes smooth {@code (1 - t)^2} Java speaker distance attenuation from {@code refDist = 2.0}
     * to {@code maxRange}.
     */
    public static float computeSpeakerAttenuation(double distance, float maxRange) {
        if (Double.isNaN(distance) || distance < 0.0D || maxRange <= SPEAKER_REF_DIST) {
            return (distance >= 0.0D && distance <= maxRange) ? 1.0f : 0.0f;
        }
        if (distance <= SPEAKER_REF_DIST) {
            return 1.0f;
        }
        if (distance >= maxRange) {
            return 0.0f;
        }
        float t = (float) ((distance - SPEAKER_REF_DIST) / (maxRange - SPEAKER_REF_DIST));
        float inv = 1.0f - t;
        return inv * inv;
    }

    public static void register() {
        if (registered) {
            return;
        }
        registered = true;
        ClientHooks hooks = new ClientHooks();
        MinecraftForge.EVENT_BUS.register(hooks);
        FMLCommonHandler.instance()
            .bus()
            .register(hooks);
        startPumpThread();
    }

    private static synchronized void startPumpThread() {
        if (running && pumpThread != null && pumpThread.isAlive()) {
            return;
        }
        running = true;
        pumpThread = new Thread(new Runnable() {

            @Override
            public void run() {
                while (running) {
                    try {
                        pumpAllStreams();
                    } catch (Throwable t) {
                        OcRiscVMod.LOG.debug("Client OpenAL audio pump error: {}", t.toString());
                    }
                    LockSupport.parkNanos(PUMP_INTERVAL_NANOS);
                }
            }
        }, "ocriscv-audio-openal-pump");
        pumpThread.setDaemon(true);
        pumpThread.setPriority(Math.min(Thread.MAX_PRIORITY, Thread.NORM_PRIORITY + 1));
        pumpThread.start();
    }

    /**
     * Handles an incoming S-&gt;C {@link PacketAudioStream} packet (called from Netty client thread).
     */
    public static void handleStreamPacket(PacketAudioStream pkt) {
        if (pkt == null) {
            return;
        }
        UUID hostUuid = pkt.getAudioNodeUuid();
        boolean isHeadphones = (pkt.mode == AudioPackets.MODE_HEADPHONES);
        String key = buildStreamKey(hostUuid, pkt.mode, pkt.spkX, pkt.spkY, pkt.spkZ);

        if ((pkt.flags & AudioPackets.STREAM_FLAG_SILENCE_END) != 0) {
            if (isHeadphones) {
                removeStreamsMatching(hostUuid, true);
            } else if (pkt.maxRange <= 0.0f) {
                // Wildcard speaker silence for this host (e.g. VM stopped, sound card removed, or departed host)
                removeStreamsMatching(hostUuid, false);
            } else {
                ClientStream existing = STREAMS.remove(key);
                if (existing != null) {
                    existing.markForClose();
                    DISPOSE_QUEUE.offer(existing);
                }
            }
            return;
        }

        ClientStream stream = STREAMS.get(key);
        if (stream == null) {
            stream = new ClientStream(key, hostUuid, isHeadphones, pkt.spkX, pkt.spkY, pkt.spkZ);
            ClientStream race = STREAMS.putIfAbsent(key, stream);
            if (race != null) {
                stream = race;
            }
        }
        stream.updateFromPacket(pkt);
    }

    /**
     * Drops all OpenAL streams cleanly (used on world unload or server disconnect).
     */
    public static void stopAllStreams(boolean safeDeleteOpenAl) {
        synchronized (AL_LOCK) {
            stopAllStreamsLocked(safeDeleteOpenAl);
        }
    }

    private static void stopAllStreamsLocked(boolean safeDeleteOpenAl) {
        boolean alOk = false;
        ALCcontext curCtx = null;
        if (safeDeleteOpenAl) {
            try {
                alOk = AL.isCreated();
                if (alOk) {
                    curCtx = ALC10.alcGetCurrentContext();
                    if (curCtx == null) {
                        alOk = false;
                    }
                }
            } catch (Throwable ignored) {
                alOk = false;
            }
        }
        int reloadEpoch = contextReloadEpoch;
        ClientStream queued;
        while ((queued = DISPOSE_QUEUE.poll()) != null) {
            queued.dispose(isSafeToDeleteAl(alOk, curCtx, reloadEpoch, queued));
        }
        for (Iterator<Map.Entry<String, ClientStream>> it = STREAMS.entrySet().iterator(); it.hasNext();) {
            Map.Entry<String, ClientStream> entry = it.next();
            it.remove();
            ClientStream s = entry.getValue();
            s.dispose(isSafeToDeleteAl(alOk, curCtx, reloadEpoch, s));
        }
    }

    /**
     * Called on F3+S {@link SoundLoadEvent}: invalidates all tracked OpenAL context handles WITHOUT
     * ever invoking {@code alDeleteSources}/{@code alDeleteBuffers} on the newly created context!
     */
    public static void onSoundSystemReloaded() {
        // Strictly increment volatile epoch; the pump thread drops stale IDs without deleting on the new context.
        contextReloadEpoch++;
    }

    private static boolean isSafeToDeleteAl(boolean alOk, ALCcontext curCtx, int reloadEpoch, ClientStream s) {
        return alOk && curCtx != null && s != null && s.boundContext != null && curCtx.equals(s.boundContext)
            && s.boundReloadEpoch == reloadEpoch;
    }

    private static void removeStreamsMatching(UUID hostUuid, boolean headphoneMode) {
        for (Iterator<Map.Entry<String, ClientStream>> it = STREAMS.entrySet().iterator(); it.hasNext();) {
            Map.Entry<String, ClientStream> e = it.next();
            ClientStream s = e.getValue();
            if (s.headphoneMode == headphoneMode && hostUuid.equals(s.hostUuid)) {
                it.remove();
                s.markForClose();
                DISPOSE_QUEUE.offer(s);
            }
        }
    }

    private static String buildStreamKey(UUID hostUuid, byte mode, int x, int y, int z) {
        if (mode == AudioPackets.MODE_HEADPHONES) {
            return "hp:" + hostUuid.toString();
        }
        return "spk:" + hostUuid.toString() + ":" + x + "," + y + "," + z;
    }

    private static void pumpAllStreams() {
        if (STREAMS.isEmpty() && DISPOSE_QUEUE.isEmpty()) {
            return;
        }
        synchronized (AL_LOCK) {
            pumpAllStreamsLocked();
        }
    }

    private static void pumpAllStreamsLocked() {
        Minecraft mc = Minecraft.getMinecraft();
        EntityPlayer player = (mc != null) ? mc.thePlayer : null;
        if (mc == null || mc.theWorld == null || player == null) {
            stopAllStreamsLocked(true);
            return;
        }

        // Strict local client check: if player stopped holding an active paired Headphones/Headset,
        // halt headphone playback immediately (<= 8 ms).
        UUID heldActiveHost = null;
        if (ItemHeadphones.isActivePlaybackEligible(player.getHeldItem())) {
            heldActiveHost = ItemHeadphones.getBoundNodeUuid(player.getHeldItem());
        }

        boolean alOk = false;
        ALCcontext curCtx = null;
        try {
            alOk = AL.isCreated();
            if (alOk) {
                curCtx = ALC10.alcGetCurrentContext();
                if (curCtx == null) {
                    alOk = false;
                }
            }
        } catch (Throwable ignored) {
            alOk = false;
        }
        int reloadEpoch = contextReloadEpoch;

        // Reclaim OpenAL sources/buffers and native Opus decoders for streams removed by SILENCE_END
        ClientStream toDispose;
        while ((toDispose = DISPOSE_QUEUE.poll()) != null) {
            toDispose.dispose(isSafeToDeleteAl(alOk, curCtx, reloadEpoch, toDispose));
        }
        if (STREAMS.isEmpty()) {
            return;
        }

        long nowNanos = System.nanoTime();
        double px = player.posX;
        double py = player.posY + player.getEyeHeight();
        double pz = player.posZ;

        // Gather live streams, prune timed-out/closed/unheld streams
        ClientStream activeHeadphone = null;
        List<ClientStream> activeSpeakers = new ArrayList<ClientStream>();
        for (Iterator<Map.Entry<String, ClientStream>> it = STREAMS.entrySet().iterator(); it.hasNext();) {
            ClientStream s = it.next()
                .getValue();
            boolean expired = s.closed || (nowNanos - s.lastActivityNanos) > STREAM_IDLE_TIMEOUT_NANOS;
            if (!expired && s.headphoneMode && (heldActiveHost == null || !heldActiveHost.equals(s.hostUuid))) {
                expired = true;
            }
            if (expired) {
                it.remove();
                s.dispose(isSafeToDeleteAl(alOk, curCtx, reloadEpoch, s));
                continue;
            }
            if (s.headphoneMode) {
                if (activeHeadphone == null) {
                    activeHeadphone = s;
                } else {
                    it.remove();
                    s.dispose(isSafeToDeleteAl(alOk, curCtx, reloadEpoch, s));
                }
            } else {
                // Anti-double-echo on client too if headphone stream is active for the same host
                if (heldActiveHost != null && heldActiveHost.equals(s.hostUuid)) {
                    s.dropStaleOpenAlIdsAndStop(isSafeToDeleteAl(alOk, curCtx, reloadEpoch, s));
                    continue;
                }
                double dx = px - (s.spkX + 0.5D);
                double dy = py - (s.spkY + 0.5D);
                double dz = pz - (s.spkZ + 0.5D);
                s.lastDistSq = dx * dx + dy * dy + dz * dz;
                activeSpeakers.add(s);
            }
        }

        // Enforce 12-source pool cap: slot 0 for Headphones, up to 11 nearest Speakers
        if (activeSpeakers.size() > MAX_SPEAKER_SOURCES) {
            Collections.sort(activeSpeakers, new Comparator<ClientStream>() {

                @Override
                public int compare(ClientStream a, ClientStream b) {
                    return Double.compare(a.lastDistSq, b.lastDistSq);
                }
            });
            for (int i = MAX_SPEAKER_SOURCES; i < activeSpeakers.size(); i++) {
                ClientStream evicted = activeSpeakers.get(i);
                evicted.dropStaleOpenAlIdsAndStop(isSafeToDeleteAl(alOk, curCtx, reloadEpoch, evicted));
            }
            activeSpeakers = activeSpeakers.subList(0, MAX_SPEAKER_SOURCES);
        }

        // Singleplayer zero-copy AudioLocalBridge drain-once fan-out per hostUuid so multiple
        // speakers on the same Sound Card never starve each other from the shared SPSC downlink ring!
        fanOutLocalDirectDownlinks(activeHeadphone, activeSpeakers, nowNanos);

        if (!alOk || curCtx == null) {
            return;
        }

        // Compute MC volume levels (fixing Paulscode AL_LISTENER master double-scaling trap!)
        float masterVol = safeSoundLevel(mc, SoundCategory.MASTER);
        float blockVol = safeSoundLevel(mc, SoundCategory.BLOCKS);
        float mediaVol = safeSoundLevel(mc, SoundCategory.RECORDS);

        if (activeHeadphone != null) {
            float gain = (masterVol <= 0.0f) ? 0.0f : clamp01(mediaVol * activeHeadphone.volume);
            activeHeadphone.pumpOpenAl(curCtx, reloadEpoch, gain, 0.0f, 0.0f, 0.0f);
        }
        for (int i = 0; i < activeSpeakers.size(); i++) {
            ClientStream spk = activeSpeakers.get(i);
            float dist = (float) Math.sqrt(spk.lastDistSq);
            float att = computeSpeakerAttenuation(dist, spk.maxRange);
            float gain = (masterVol <= 0.0f) ? 0.0f : clamp01(blockVol * spk.volume * att);
            spk.pumpOpenAl(curCtx, reloadEpoch, gain, spk.spkX + 0.5f, spk.spkY + 0.5f, spk.spkZ + 0.5f);
        }
    }

    private static void fanOutLocalDirectDownlinks(ClientStream activeHeadphone, List<ClientStream> activeSpeakers,
        long nowNanos) {
        Map<UUID, List<ClientStream>> byHost = null;
        if (activeHeadphone != null && activeHeadphone.localDirect) {
            byHost = new HashMap<UUID, List<ClientStream>>();
            List<ClientStream> list = new ArrayList<ClientStream>(1);
            list.add(activeHeadphone);
            byHost.put(activeHeadphone.hostUuid, list);
        }
        for (int i = 0; i < activeSpeakers.size(); i++) {
            ClientStream spk = activeSpeakers.get(i);
            if (!spk.localDirect) {
                continue;
            }
            if (byHost == null) {
                byHost = new HashMap<UUID, List<ClientStream>>();
            }
            List<ClientStream> list = byHost.get(spk.hostUuid);
            if (list == null) {
                list = new ArrayList<ClientStream>(2);
                byHost.put(spk.hostUuid, list);
            }
            list.add(spk);
        }
        if (byHost == null) {
            return;
        }
        short[] stereoScratch = new short[FRAME_SAMPLES * 2];
        for (Map.Entry<UUID, List<ClientStream>> entry : byHost.entrySet()) {
            AudioDirectRingBuffer direct = AudioLocalBridge.getDownlink(entry.getKey());
            if (direct == null || !direct.isActive()) {
                continue;
            }
            List<ClientStream> targets = entry.getValue();
            int drained = 0;
            while (drained < 4 && direct.availableFrames() >= FRAME_SAMPLES) {
                int got = direct.readFrames(stereoScratch, 0, FRAME_SAMPLES);
                if (got <= 0) {
                    break;
                }
                for (int t = 0; t < targets.size(); t++) {
                    targets.get(t)
                        .pushLocalDirectStereoFrames(stereoScratch, got, nowNanos);
                }
                drained++;
            }
        }
    }

    private static float safeSoundLevel(Minecraft mc, SoundCategory cat) {
        try {
            return (mc != null && mc.gameSettings != null) ? mc.gameSettings.getSoundLevel(cat) : 1.0f;
        } catch (Throwable ignored) {
            return 1.0f;
        }
    }

    private static float clamp01(float v) {
        if (Float.isNaN(v) || v <= 0.0f) {
            return 0.0f;
        }
        return (v >= 1.0f) ? 1.0f : v;
    }

    // -------------------------------------------------------------------------
    // Per-Stream Decoder & OpenAL Source Queue
    // -------------------------------------------------------------------------

    private static final class ClientStream {

        final String key;
        final UUID hostUuid;
        final boolean headphoneMode;
        final int spkX;
        final int spkY;
        final int spkZ;
        final int outChannels; // 2 for Headphones, 1 for 3D Speaker

        volatile float maxRange = 24.0f;
        volatile float volume = 1.0f;
        volatile boolean localDirect;
        volatile long lastActivityNanos = System.nanoTime();
        volatile boolean closed;
        double lastDistSq;

        // Decoded PCM ring buffer (48 kHz, outChannels)
        private final AudioDirectRingBuffer pcmQueue;
        private final Object decodeLock = new Object();
        private long opusDecHandle;
        private int opusDecChannels;
        private int lastEpoch = -1;
        private int lastSeq = -1;
        private final short[] decScratch = new short[FRAME_SAMPLES * 2];
        private final short[] monoScratch = new short[FRAME_SAMPLES];
        private final short[] localReadScratch = new short[FRAME_SAMPLES * 2];

        // OpenAL resources (owned strictly by pump thread)
        private ALCcontext boundContext;
        private int boundReloadEpoch = -1;
        private int alSource;
        private int[] alBuffers;
        private final List<Integer> freeBuffers = new ArrayList<Integer>(BUFFERS_PER_STREAM);
        private boolean startedPlaying;
        private final ByteBuffer uploadBuf;
        private final IntBuffer singleIntBuf = BufferUtils.createIntBuffer(1);

        ClientStream(String key, UUID hostUuid, boolean headphoneMode, int spkX, int spkY, int spkZ) {
            this.key = key;
            this.hostUuid = hostUuid;
            this.headphoneMode = headphoneMode;
            this.spkX = spkX;
            this.spkY = spkY;
            this.spkZ = spkZ;
            this.outChannels = headphoneMode ? 2 : 1;
            this.pcmQueue = new AudioDirectRingBuffer(
                8192,
                this.outChannels,
                AudioDirectRingBuffer.OverrunPolicy.DROP_OLDEST);
            this.uploadBuf = ByteBuffer.allocateDirect(FRAME_SAMPLES * this.outChannels * 2)
                .order(ByteOrder.LITTLE_ENDIAN);
        }

        void markForClose() {
            this.closed = true;
        }

        void updateFromPacket(PacketAudioStream pkt) {
            this.lastActivityNanos = System.nanoTime();
            this.maxRange = (pkt.maxRange > 0.0f) ? pkt.maxRange : 24.0f;
            this.volume = Math.max(0.0f, Math.min(2.0f, pkt.volume));
            boolean isLocal = (pkt.flags & AudioPackets.STREAM_FLAG_LOCAL_DIRECT) != 0
                && !OcRiscVConfig.audioForceNetworkCodecInSingleplayer;
            this.localDirect = isLocal;
            if (isLocal || pkt.frames == null || pkt.frames.length == 0) {
                return;
            }

            synchronized (decodeLock) {
                if (closed) {
                    return;
                }
                int pktChannels = (pkt.channels == 2) ? 2 : 1;
                if (pkt.epoch != lastEpoch) {
                    lastEpoch = pkt.epoch;
                    lastSeq = pkt.seq - 1;
                } else if (lastSeq >= 0 && pkt.seq > lastSeq + 1 && pkt.seq - lastSeq <= 4) {
                    // Packet loss gap -> run smooth PLC for up to 3 missing packets
                    int missing = Math.min(3, pkt.seq - lastSeq - 1);
                    for (int m = 0; m < missing; m++) {
                        if (pkt.codec == AudioPackets.CODEC_OPUS && opusDecHandle != 0L) {
                            int got = NativeAudioBridge.decodePlc(opusDecHandle, decScratch, 0, FRAME_SAMPLES);
                            if (got > 0) {
                                pushDecodedPcmLocked(decScratch, got, opusDecChannels);
                            }
                        } else {
                            ImaAdpcmCodec.decodeSilence(decScratch, 0, FRAME_SAMPLES, pktChannels);
                            pushDecodedPcmLocked(decScratch, FRAME_SAMPLES, pktChannels);
                        }
                    }
                }
                lastSeq = pkt.seq;

                for (int i = 0; i < pkt.frames.length; i++) {
                    byte[] frame = pkt.frames[i];
                    if (frame == null || frame.length == 0) {
                        continue;
                    }
                    int decoded = 0;
                    if (pkt.codec == AudioPackets.CODEC_OPUS && NativeAudioBridge.isOpusAvailable()) {
                        if (opusDecHandle == 0L || opusDecChannels != pktChannels) {
                            if (opusDecHandle != 0L) {
                                NativeAudioBridge.destroyDecoder(opusDecHandle);
                                opusDecHandle = 0L;
                            }
                            opusDecHandle = NativeAudioBridge
                                .createDecoder(AudioHostChannel.CANONICAL_SAMPLE_RATE, pktChannels);
                            opusDecChannels = pktChannels;
                        }
                        if (opusDecHandle != 0L) {
                            decoded = NativeAudioBridge
                                .decodeFrame(opusDecHandle, frame, 0, frame.length, decScratch, 0, FRAME_SAMPLES);
                        }
                    } else if (pkt.codec == AudioPackets.CODEC_ADPCM) {
                        decoded = ImaAdpcmCodec
                            .decodeFrame(frame, 0, frame.length, FRAME_SAMPLES, pktChannels, decScratch, 0);
                    } else if (pkt.codec == AudioPackets.CODEC_PCM) {
                        int bytesPerFrame = pktChannels * 2;
                        int nFrames = Math.min(FRAME_SAMPLES, frame.length / bytesPerFrame);
                        int samples = nFrames * pktChannels;
                        for (int s = 0; s < samples; s++) {
                            int lo = frame[s * 2] & 0xFF;
                            int hi = frame[s * 2 + 1];
                            decScratch[s] = (short) (lo | (hi << 8));
                        }
                        decoded = nFrames;
                    }
                    if (decoded > 0) {
                        pushDecodedPcmLocked(decScratch, decoded, pktChannels);
                    }
                }
            }
        }

        private void pushDecodedPcmLocked(short[] pcm, int frames, int srcChannels) {
            if (srcChannels == outChannels) {
                pcmQueue.writeFrames(pcm, 0, frames);
            } else if (srcChannels == 2 && outChannels == 1) {
                for (int i = 0; i < frames; i++) {
                    monoScratch[i] = (short) ((pcm[i * 2] + pcm[i * 2 + 1]) >> 1);
                }
                pcmQueue.writeFrames(monoScratch, 0, frames);
            } else {
                // 1 -> 2 upmix
                short[] stereo = new short[frames * 2];
                for (int i = 0; i < frames; i++) {
                    stereo[i * 2] = pcm[i];
                    stereo[i * 2 + 1] = pcm[i];
                }
                pcmQueue.writeFrames(stereo, 0, frames);
            }
        }

        void dropStaleOpenAlIdsWithoutDelete() {
            boundContext = null;
            alSource = 0;
            alBuffers = null;
            freeBuffers.clear();
            startedPlaying = false;
        }

        void dropStaleOpenAlIdsAndStop(boolean safeDelete) {
            if (safeDelete && alSource != 0) {
                try {
                    AL10.alSourceStop(alSource);
                    AL10.alSourcei(alSource, AL10.AL_BUFFER, 0);
                    AL10.alDeleteSources(alSource);
                    if (alBuffers != null) {
                        IntBuffer bufIds = BufferUtils.createIntBuffer(alBuffers.length);
                        bufIds.put(alBuffers);
                        bufIds.flip();
                        AL10.alDeleteBuffers(bufIds);
                    }
                } catch (Throwable ignored) {}
            }
            dropStaleOpenAlIdsWithoutDelete();
        }

        void dispose(boolean safeDeleteOpenAl) {
            closed = true;
            dropStaleOpenAlIdsAndStop(safeDeleteOpenAl);
            pcmQueue.deactivate();
            synchronized (decodeLock) {
                if (opusDecHandle != 0L) {
                    NativeAudioBridge.destroyDecoder(opusDecHandle);
                    opusDecHandle = 0L;
                }
            }
        }

        void pushLocalDirectStereoFrames(short[] stereoPcm, int frames, long nowNanos) {
            if (closed || frames <= 0) {
                return;
            }
            if (outChannels == 2) {
                pcmQueue.writeFrames(stereoPcm, 0, frames);
            } else {
                for (int i = 0; i < frames; i++) {
                    monoScratch[i] = (short) ((stereoPcm[i * 2] + stereoPcm[i * 2 + 1]) >> 1);
                }
                pcmQueue.writeFrames(monoScratch, 0, frames);
            }
            lastActivityNanos = nowNanos;
        }

        void pumpOpenAl(ALCcontext curCtx, int reloadEpoch, float gain, float x, float y, float z) {
            // 1. F3+S OpenAL context-reload check: drop stale IDs WITHOUT deleting on new context!
            if (alSource != 0 && (boundContext == null || !curCtx.equals(boundContext)
                || boundReloadEpoch != reloadEpoch)) {
                dropStaleOpenAlIdsWithoutDelete();
            }

            // 2. Lazily create OpenAL source + 16 buffers on current context
            if (alSource == 0) {
                int src = AL10.alGenSources();
                if (AL10.alGetError() != AL10.AL_NO_ERROR || src == 0) {
                    return;
                }
                IntBuffer genBufs = BufferUtils.createIntBuffer(BUFFERS_PER_STREAM);
                AL10.alGenBuffers(genBufs);
                if (AL10.alGetError() != AL10.AL_NO_ERROR) {
                    AL10.alDeleteSources(src);
                    return;
                }
                alSource = src;
                alBuffers = new int[BUFFERS_PER_STREAM];
                freeBuffers.clear();
                for (int i = 0; i < BUFFERS_PER_STREAM; i++) {
                    alBuffers[i] = genBufs.get(i);
                    freeBuffers.add(Integer.valueOf(alBuffers[i]));
                }
                boundContext = curCtx;
                boundReloadEpoch = reloadEpoch;
                startedPlaying = false;

                AL10.alSourcef(alSource, AL10.AL_PITCH, 1.0f);
                AL10.alSourcef(alSource, AL10.AL_ROLLOFF_FACTOR, 0.0f);
                AL10.alSourcei(alSource, AL10.AL_LOOPING, AL10.AL_FALSE);
                AL10.alSourcei(alSource, AL10.AL_SOURCE_RELATIVE, headphoneMode ? AL10.AL_TRUE : AL10.AL_FALSE);
            }

            // 4. Update gain & spatial coordinates
            AL10.alSourcef(alSource, AL10.AL_GAIN, gain);
            if (headphoneMode) {
                AL10.alSource3f(alSource, AL10.AL_POSITION, 0.0f, 0.0f, 0.0f);
            } else {
                AL10.alSource3f(alSource, AL10.AL_POSITION, x, y, z);
            }

            // 5. Reclaim processed OpenAL buffers
            int processed = AL10.alGetSourcei(alSource, AL10.AL_BUFFERS_PROCESSED);
            while (processed > 0) {
                singleIntBuf.clear();
                AL10.alSourceUnqueueBuffers(alSource, singleIntBuf);
                int id = singleIntBuf.get(0);
                if (id != 0) {
                    freeBuffers.add(Integer.valueOf(id));
                }
                processed--;
            }

            // 6. Adaptive overrun drop if > 200 ms queued
            int queued = AL10.alGetSourcei(alSource, AL10.AL_BUFFERS_QUEUED);
            if (queued >= MAX_QUEUED_BUFFERS && pcmQueue.availableFrames() > FRAME_SAMPLES * 4) {
                pcmQueue.clear();
            }

            // 7. Queue fresh 20 ms buffers from pcmQueue
            int alFormat = headphoneMode ? AL10.AL_FORMAT_STEREO16 : AL10.AL_FORMAT_MONO16;
            short[] frameOut = headphoneMode ? localReadScratch : monoScratch;
            while (!freeBuffers.isEmpty() && queued < MAX_QUEUED_BUFFERS
                && pcmQueue.availableFrames() >= FRAME_SAMPLES) {
                int got = pcmQueue.readFrames(frameOut, 0, FRAME_SAMPLES);
                if (got <= 0) {
                    break;
                }
                int bufId = freeBuffers.remove(freeBuffers.size() - 1)
                    .intValue();
                uploadBuf.clear();
                int sampleCount = got * outChannels;
                for (int i = 0; i < sampleCount; i++) {
                    uploadBuf.putShort(frameOut[i]);
                }
                uploadBuf.flip();
                AL10.alBufferData(bufId, alFormat, uploadBuf, AudioHostChannel.CANONICAL_SAMPLE_RATE);
                AL10.alSourceQueueBuffers(alSource, bufId);
                queued++;
            }

            // 8. Start/resume playback once pre-buffer threshold reached
            int prebuf = localDirect ? PREBUFFER_FRAMES_LOCAL : PREBUFFER_FRAMES_REMOTE;
            int state = AL10.alGetSourcei(alSource, AL10.AL_SOURCE_STATE);
            if (state != AL10.AL_PLAYING) {
                if ((startedPlaying && queued > 0) || queued >= prebuf) {
                    AL10.alSourcePlay(alSource);
                    startedPlaying = true;
                }
            }
        }
    }

    @SideOnly(Side.CLIENT)
    public static final class ClientHooks {

        @SubscribeEvent
        public void onSoundLoad(SoundLoadEvent event) {
            onSoundSystemReloaded();
        }

        @SubscribeEvent
        public void onWorldUnload(WorldEvent.Unload event) {
            if (event != null && event.world != null && event.world.isRemote) {
                stopAllStreams(true);
                AudioClientMicCapture.forceShutdownImmediate();
            }
        }

        @SubscribeEvent
        public void onClientDisconnect(FMLNetworkEvent.ClientDisconnectionFromServerEvent event) {
            stopAllStreams(true);
            AudioClientMicCapture.forceShutdownImmediate();
            AudioClientKeyHandler.resetOnDisconnect();
        }
    }
}
