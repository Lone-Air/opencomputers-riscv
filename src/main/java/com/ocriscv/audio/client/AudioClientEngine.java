package com.ocriscv.audio.client;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import net.minecraft.client.Minecraft;
import net.minecraft.client.audio.SoundCategory;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.ItemStack;
import net.minecraftforge.client.event.sound.SoundLoadEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.world.WorldEvent;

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
import com.ocriscv.audio.ItemPortableSpeaker;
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
 * <li><b>F3+S Context-Reload &amp; lwjgl3ify Safety:</b> Synchronizes OpenAL calls under
 * Paulscode's {@code SoundSystemConfig.THREAD_SYNC} monitor (strict lock order {@code AL_LOCK}
 * -&gt; {@code THREAD_SYNC}), extracts the raw native {@code long} handle from {@code ALCcontext}
 * (never relying on {@code ALCcontext.equals()}), and on {@link SoundLoadEvent} or handle/epoch
 * mismatch drops stale source/buffer IDs WITHOUT calling {@code alDeleteSources}/{@code alDeleteBuffers}
 * on the new context.</li>
 * <li><b>Master Volume Double-Scaling Fix:</b> Scales source {@code AL_GAIN} by
 * {@link SoundCategory#BLOCKS} (Speaker) or {@link SoundCategory#RECORDS} (Headphones) times
 * block/item volume, hard-muting when {@link SoundCategory#MASTER} {@code <= 0.0f}.</li>
 * <li><b>3D Speaker Spatialization:</b> Downmixes to {@code AL_FORMAT_MONO16}, sets
 * {@code AL_SOURCE_RELATIVE = AL_FALSE}, {@code AL_POSITION = (x+0.5, y+0.5, z+0.5)}, and
 * {@code AL_ROLLOFF_FACTOR = 0.0f} with smooth {@code (1 - t)^2} Java distance attenuation.</li>
 * <li><b>Headphones / Headset:</b> Full {@code AL_FORMAT_STEREO16},
 * {@code AL_SOURCE_RELATIVE = AL_TRUE}, {@code AL_POSITION = (0, 0, 0)}.</li>
 * <li><b>Source Pool Cap:</b> Dedicated 8 ms daemon pump thread, 24 queued 20 ms buffers per
 * stream (480 ms pool) with re-prebuffering on underrun, smooth micro-pitch drift tracking, and
 * capped at 12 total OpenAL sources (slot 0 reserved for Headphones, up to 11 nearest Speakers) so
 * Paulscode never starves.</li>
 * </ul>
 */
@SideOnly(Side.CLIENT)
public final class AudioClientEngine {

    public static final int MAX_OPENAL_SOURCES = 12;
    public static final int MAX_SPEAKER_SOURCES = MAX_OPENAL_SOURCES - 1; // 11 (slot 0 reserved for Headphones)
    public static final int BUFFERS_PER_STREAM = AudioPlaybackBufferController.BUFFERS_PER_STREAM; // 24 (480 ms)
    public static final int FRAME_SAMPLES = AudioPlaybackBufferController.FRAME_SAMPLES; // 960 (20 ms @ 48 kHz)
    public static final float SPEAKER_REF_DIST = 2.0f;

    private static final long PUMP_INTERVAL_NANOS = 8_000_000L; // 8 ms
    private static final long STREAM_IDLE_TIMEOUT_NANOS = 1_500_000_000L; // 1.5 s (keeps OpenAL source warm across brief DTX pauses)
    private static final int MAX_QUEUED_BUFFERS = AudioPlaybackBufferController.MAX_QUEUED_BUFFERS; // 16 (320 ms)

    /** Safe non-zero context handle fallback when AL.isCreated() is true but native pointer cannot be inspected. */
    public static final long CONTEXT_HANDLE_FALLBACK = 1L;

    private static final Object AL_LOCK = new Object();
    private static final ConcurrentHashMap<String, ClientStream> STREAMS = new ConcurrentHashMap<String, ClientStream>();
    private static final ConcurrentLinkedQueue<ClientStream> DISPOSE_QUEUE = new ConcurrentLinkedQueue<ClientStream>();
    private static volatile boolean registered;
    private static volatile boolean running;
    private static final AtomicInteger CONTEXT_RELOAD_EPOCH = new AtomicInteger(0);
    private static Thread pumpThread;

    // One-shot WARN flags so OpenAL/lwjgl3ify failures are never silently swallowed forever
    private static final AtomicBoolean LOGGED_ALC_PROBE_WARN = new AtomicBoolean(false);
    private static final AtomicBoolean LOGGED_AL_GEN_WARN = new AtomicBoolean(false);
    private static final AtomicBoolean LOGGED_PUMP_WARN = new AtomicBoolean(false);

    // Immutable volatile pair for lock-free thread-safe lwjgl3ify ALCcontext handle extraction
    private static final class CachedContextField {

        final Class<?> cls;
        final Field field;

        CachedContextField(Class<?> cls, Field field) {
            this.cls = cls;
            this.field = field;
        }
    }

    // Cached reflective helpers for lwjgl3ify ALCcontext handle extraction, AL.getContext(), and Paulscode THREAD_SYNC
    private static volatile CachedContextField cachedCtxField;
    private static volatile boolean cachedAlGetContextSearched;
    private static volatile Method cachedAlGetContextMethod;
    private static volatile boolean cachedPaulscodeSyncSearched;
    private static volatile Object cachedPaulscodeThreadSync;

    private AudioClientEngine() {}

    /**
     * Extracts the raw native OpenAL context handle from an LWJGL 2 / {@code lwjgl3ify}
     * {@code ALCcontext} wrapper via cached reflection so wrapper allocation without {@code equals()}
     * override never drops live OpenAL sources.
     *
     * @return native handle, {@link #CONTEXT_HANDLE_FALLBACK} if wrapper is non-null without an
     *         accessible native field, or {@code 0L} if {@code ctx == null}
     */
    public static long extractContextHandle(Object ctx) {
        if (ctx == null) {
            return 0L;
        }
        Class<?> cls = ctx.getClass();
        CachedContextField cached = cachedCtxField;
        Field field;
        if (cached != null && cached.cls == cls) {
            field = cached.field;
        } else {
            field = findContextHandleField(cls);
            cachedCtxField = new CachedContextField(cls, field);
        }
        if (field != null) {
            try {
                if (field.getType() == long.class) {
                    long h = field.getLong(ctx);
                    return (h != 0L) ? h : CONTEXT_HANDLE_FALLBACK;
                }
                if (field.getType() == int.class) {
                    long h = field.getInt(ctx) & 0xFFFF_FFFFL;
                    return (h != 0L) ? h : CONTEXT_HANDLE_FALLBACK;
                }
            } catch (Throwable ignored) {}
        }
        return CONTEXT_HANDLE_FALLBACK;
    }

    /**
     * Resolves a stable non-zero OpenAL context handle when {@code alCreated} is {@code true},
     * preferring {@code alcCurrentCtx}, falling back to {@code alFallbackCtx}, and finally to
     * {@link #CONTEXT_HANDLE_FALLBACK} tracked by {@code contextReloadEpoch}.
     */
    public static long resolveContextHandle(boolean alCreated, Object alcCurrentCtx, Object alFallbackCtx) {
        if (!alCreated) {
            return 0L;
        }
        long handle = extractContextHandle(alcCurrentCtx);
        if (handle != 0L) {
            return handle;
        }
        handle = extractContextHandle(alFallbackCtx);
        if (handle != 0L) {
            return handle;
        }
        return CONTEXT_HANDLE_FALLBACK;
    }

    /**
     * Returns {@code true} iff two OpenAL context handles and reload epochs denote the exact same
     * live OpenAL context.
     */
    public static boolean isSameContextHandle(long boundHandle, int boundEpoch, long currentHandle, int currentEpoch) {
        return boundHandle != 0L && currentHandle != 0L && boundHandle == currentHandle && boundEpoch == currentEpoch;
    }

    private static Field findContextHandleField(Class<?> cls) {
        String[] preferred = new String[] { "context", "handle", "pointer", "address", "alcContext" };
        for (int p = 0; p < preferred.length; p++) {
            for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
                try {
                    Field f = c.getDeclaredField(preferred[p]);
                    if (!Modifier.isStatic(f.getModifiers())
                        && (f.getType() == long.class || f.getType() == int.class)) {
                        f.setAccessible(true);
                        return f;
                    }
                } catch (Throwable ignored) {}
            }
        }
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Field[] fields = c.getDeclaredFields();
                for (int i = 0; i < fields.length; i++) {
                    Field f = fields[i];
                    if (!Modifier.isStatic(f.getModifiers()) && f.getType() == long.class) {
                        f.setAccessible(true);
                        return f;
                    }
                }
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private static Object invokeAlGetContextFallback() {
        Method m = cachedAlGetContextMethod;
        if (!cachedAlGetContextSearched) {
            try {
                m = AL.class.getMethod("getContext");
                m.setAccessible(true);
                cachedAlGetContextMethod = m;
            } catch (Throwable ignored) {
                cachedAlGetContextMethod = null;
            } finally {
                cachedAlGetContextSearched = true;
            }
        }
        if (m == null) {
            return null;
        }
        try {
            return m.invoke(null);
        } catch (Throwable t) {
            if (LOGGED_ALC_PROBE_WARN.compareAndSet(false, true)) {
                OcRiscVMod.LOG.warn("OpenAL AL.getContext() fallback failed; using epoch-tracked handle: {}",
                    t.toString());
            }
            return null;
        }
    }

    private static Object getPaulscodeThreadSync() {
        if (!cachedPaulscodeSyncSearched) {
            try {
                Class<?> cfgClass = Class.forName("paulscode.sound.SoundSystemConfig");
                Field f = cfgClass.getField("THREAD_SYNC");
                cachedPaulscodeThreadSync = f.get(null);
            } catch (Throwable ignored) {
                cachedPaulscodeThreadSync = null;
            } finally {
                cachedPaulscodeSyncSearched = true;
            }
        }
        return cachedPaulscodeThreadSync;
    }

    private static long probeCurrentOpenAlContextHandleLocked() {
        boolean alCreated;
        try {
            alCreated = AL.isCreated();
        } catch (Throwable t) {
            if (LOGGED_ALC_PROBE_WARN.compareAndSet(false, true)) {
                OcRiscVMod.LOG.warn("OpenAL AL.isCreated() check failed: {}", t.toString());
            }
            return 0L;
        }
        if (!alCreated) {
            return 0L;
        }
        ALCcontext curCtx = null;
        try {
            curCtx = ALC10.alcGetCurrentContext();
        } catch (Throwable t) {
            if (LOGGED_ALC_PROBE_WARN.compareAndSet(false, true)) {
                OcRiscVMod.LOG.warn(
                    "OpenAL ALC10.alcGetCurrentContext() failed while AL.isCreated()==true; using fallback: {}",
                    t.toString());
            }
        }
        Object fallbackCtx = (curCtx == null) ? invokeAlGetContextFallback() : null;
        return resolveContextHandle(true, curCtx, fallbackCtx);
    }

    private static void clearStaleAlErrors() {
        for (int i = 0; i < 8 && AL10.alGetError() != AL10.AL_NO_ERROR; i++) {}
    }

    private static void logAlGenWarningOnce(String op, int alErr, int srcId) {
        if (LOGGED_AL_GEN_WARN.compareAndSet(false, true)) {
            OcRiscVMod.LOG.warn("OpenAL {} failed (alError=0x{}, src={}); audio stream playback may retry", op,
                Integer.toHexString(alErr), Integer.valueOf(srcId));
        }
    }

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
                        if (LOGGED_PUMP_WARN.compareAndSet(false, true)) {
                            OcRiscVMod.LOG.warn("Client OpenAL audio pump error: {}", t.toString());
                        } else {
                            OcRiscVMod.LOG.debug("Client OpenAL audio pump error: {}", t.toString());
                        }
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
        boolean isPortableSelf = (pkt.mode == AudioPackets.MODE_PORTABLE_SPEAKER)
            && ((pkt.flags & AudioPackets.STREAM_FLAG_PORTABLE_SELF) != 0);
        String key = buildStreamKey(hostUuid, pkt.mode, pkt.flags, pkt.spkX, pkt.spkY, pkt.spkZ);

        boolean isHardStop = (pkt.flags & AudioPackets.STREAM_FLAG_HARD_STOP) != 0;
        boolean isSilenceEnd = (pkt.flags & AudioPackets.STREAM_FLAG_SILENCE_END) != 0;

        if (isHardStop || (isSilenceEnd && pkt.maxRange <= 0.0f)) {
            // Immediate hard stop: departed listener, unheld/unpowered headphones/portable speaker, or removed host (<= 8 ms mute)
            if (isHeadphones) {
                removeStreamsMatching(hostUuid, true);
            } else if (pkt.maxRange <= 0.0f) {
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

        if (isSilenceEnd) {
            // Graceful DTX / end-of-playback: mark stream draining and sync lastSeq so resuming
            // within the 600 ms drain window never injects a spurious PLC/silence frame!
            long nowNanos = System.nanoTime();
            if (isHeadphones) {
                markStreamsDrainingMatching(hostUuid, true, nowNanos, pkt.epoch, pkt.seq);
            } else {
                ClientStream existing = STREAMS.get(key);
                if (existing != null) {
                    existing.markDraining(nowNanos, pkt.epoch, pkt.seq);
                }
            }
            return;
        }

        ClientStream stream = STREAMS.get(key);
        if (stream == null) {
            stream = new ClientStream(key, hostUuid, isHeadphones, isPortableSelf, pkt.spkX, pkt.spkY, pkt.spkZ);
            ClientStream race = STREAMS.putIfAbsent(key, stream);
            if (race != null) {
                stream = race;
            }
        }
        if (!stream.updateFromPacket(pkt)) {
            // Pump thread just closed this stream on drain/timeout; atomically replace with a fresh stream.
            STREAMS.remove(key, stream);
            ClientStream fresh = new ClientStream(
                key,
                hostUuid,
                isHeadphones,
                isPortableSelf,
                pkt.spkX,
                pkt.spkY,
                pkt.spkZ);
            ClientStream race = STREAMS.putIfAbsent(key, fresh);
            ClientStream target = (race != null) ? race : fresh;
            target.updateFromPacket(pkt);
        }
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
        List<ClientStream> toDispose = new ArrayList<ClientStream>();
        ClientStream queued;
        while ((queued = DISPOSE_QUEUE.poll()) != null) {
            toDispose.add(queued);
        }
        for (Iterator<Map.Entry<String, ClientStream>> it = STREAMS.entrySet().iterator(); it.hasNext();) {
            Map.Entry<String, ClientStream> entry = it.next();
            it.remove();
            toDispose.add(entry.getValue());
        }
        if (toDispose.isEmpty()) {
            return;
        }
        if (safeDeleteOpenAl) {
            Object threadSync = getPaulscodeThreadSync();
            if (threadSync != null) {
                synchronized (threadSync) {
                    disposeOpenAlHandlesUnderThreadSync(toDispose);
                }
            } else {
                disposeOpenAlHandlesUnderThreadSync(toDispose);
            }
        } else {
            for (int i = 0; i < toDispose.size(); i++) {
                toDispose.get(i)
                    .disposeOpenAlOnly(false);
            }
        }
        for (int i = 0; i < toDispose.size(); i++) {
            toDispose.get(i)
                .disposeNonOpenAl();
        }
    }

    private static void disposeOpenAlHandlesUnderThreadSync(List<ClientStream> toDispose) {
        long curCtxHandle = probeCurrentOpenAlContextHandleLocked();
        boolean alOk = (curCtxHandle != 0L);
        int reloadEpoch = CONTEXT_RELOAD_EPOCH.get();
        for (int i = 0; i < toDispose.size(); i++) {
            ClientStream s = toDispose.get(i);
            s.disposeOpenAlOnly(isSafeToDeleteAl(alOk, curCtxHandle, reloadEpoch, s));
        }
    }

    /**
     * Called on F3+S {@link SoundLoadEvent}: invalidates all tracked OpenAL context handles WITHOUT
     * ever invoking {@code alDeleteSources}/{@code alDeleteBuffers} on the newly created context!
     */
    public static void onSoundSystemReloaded() {
        // Strictly lock-free atomic increment; the pump thread drops stale IDs without deleting on the new context.
        CONTEXT_RELOAD_EPOCH.incrementAndGet();
    }

    /** Test helper: returns number of active (including draining) client streams. */
    public static int getActiveStreamCountForTest() {
        return STREAMS.size();
    }

    /** Test helper: returns whether the identified client stream is currently in graceful draining state. */
    public static boolean isStreamDrainingForTest(UUID hostUuid, byte mode, int spkX, int spkY, int spkZ) {
        return isStreamDrainingForTest(hostUuid, mode, (byte) 0, spkX, spkY, spkZ);
    }

    /** Test helper: returns whether the identified client stream (with flags) is currently draining. */
    public static boolean isStreamDrainingForTest(UUID hostUuid, byte mode, byte flags, int spkX, int spkY, int spkZ) {
        if (hostUuid == null) {
            return false;
        }
        ClientStream s = STREAMS.get(buildStreamKey(hostUuid, mode, flags, spkX, spkY, spkZ));
        return s != null && s.draining;
    }

    /** Test helper: clears all client streams without touching OpenAL (for headless unit tests). */
    public static void clearStreamsForTest() {
        stopAllStreams(false);
    }

    /** Test helper: returns number of PLC / silence concealment frames injected on the identified stream. */
    public static long getStreamPlcFramesForTest(UUID hostUuid, byte mode, int spkX, int spkY, int spkZ) {
        if (hostUuid == null) {
            return 0L;
        }
        ClientStream s = STREAMS.get(buildStreamKey(hostUuid, mode, (byte) 0, spkX, spkY, spkZ));
        return (s != null) ? s.getPlcFramesInjected() : 0L;
    }

    /** Test helper: returns number of PCM frames currently buffered in the identified stream's ring queue. */
    public static int getStreamBufferedFramesForTest(UUID hostUuid, byte mode, int spkX, int spkY, int spkZ) {
        if (hostUuid == null) {
            return 0;
        }
        ClientStream s = STREAMS.get(buildStreamKey(hostUuid, mode, (byte) 0, spkX, spkY, spkZ));
        return (s != null) ? s.pcmQueue.availableFrames() : 0;
    }

    private static boolean isSafeToDeleteAl(boolean alOk, long curCtxHandle, int reloadEpoch, ClientStream s) {
        return alOk && s != null
            && isSameContextHandle(s.boundContextHandle, s.boundReloadEpoch, curCtxHandle, reloadEpoch);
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

    private static void markStreamsDrainingMatching(UUID hostUuid, boolean headphoneMode, long nowNanos, int epoch,
        int seq) {
        for (ClientStream s : STREAMS.values()) {
            if (s.headphoneMode == headphoneMode && hostUuid.equals(s.hostUuid)) {
                s.markDraining(nowNanos, epoch, seq);
            }
        }
    }

    private static String buildStreamKey(UUID hostUuid, byte mode, byte flags, int x, int y, int z) {
        if (mode == AudioPackets.MODE_HEADPHONES) {
            return "hp:" + hostUuid.toString();
        }
        if (mode == AudioPackets.MODE_PORTABLE_SPEAKER) {
            if ((flags & AudioPackets.STREAM_FLAG_PORTABLE_SELF) != 0) {
                return "pspk_self:" + hostUuid.toString();
            }
            return "pspk:" + hostUuid.toString();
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

        // Strict local client check: if player stopped holding/wearing an active paired
        // Headphones/Headset (hand, Helmet slot, or Baubles), or walked outside the configured
        // wireless distance / into another dimension, halt headphone playback immediately (<= 8 ms).
        double maxHpRange = OcRiscVConfig.getAudioHeadphoneRangeClamped();
        UUID heldActiveHost = null;
        ItemStack activeHp = ItemHeadphones.findActiveHeadphones(player);
        if (ItemHeadphones.isActivePlaybackEligible(activeHp)
            && ItemHeadphones.isWithinWirelessRange(
                activeHp,
                player.dimension,
                player.posX,
                player.posY,
                player.posZ,
                maxHpRange)) {
            heldActiveHost = ItemHeadphones.getBoundNodeUuid(activeHp);
        }

        // Phase 1 (OUTSIDE Paulscode THREAD_SYNC): prune expired streams, sort nearest speakers,
        // drain zero-copy AudioLocalBridge downlinks, and compute MC volume levels so Paulscode
        // .ogg loading or background music streaming never stalls ring draining or PCM buffering!
        List<ClientStream> toDispose = new ArrayList<ClientStream>();
        ClientStream queuedDispose;
        while ((queuedDispose = DISPOSE_QUEUE.poll()) != null) {
            toDispose.add(queuedDispose);
        }

        long nowNanos = System.nanoTime();
        double px = player.posX;
        double py = player.posY + player.getEyeHeight();
        double pz = player.posZ;

        ClientStream activeHeadphone = null;
        List<ClientStream> activeSpeakers = new ArrayList<ClientStream>();
        List<ClientStream> toStopAlOnly = new ArrayList<ClientStream>();

        for (Iterator<Map.Entry<String, ClientStream>> it = STREAMS.entrySet().iterator(); it.hasNext();) {
            ClientStream s = it.next()
                .getValue();
            boolean expired = s.closed;
            if (!expired && (nowNanos - s.lastActivityNanos) > STREAM_IDLE_TIMEOUT_NANOS) {
                expired = true;
            }
            if (!expired && s.headphoneMode && (heldActiveHost == null || !heldActiveHost.equals(s.hostUuid))) {
                expired = true;
            }
            if (!expired && s.portableSelf
                && !ItemPortableSpeaker.hasActivePortableSpeakerForHostInRange(player, s.hostUuid, maxHpRange)) {
                expired = true;
            }
            if (expired) {
                it.remove();
                toDispose.add(s);
                continue;
            }
            if (s.headphoneMode) {
                if (activeHeadphone == null) {
                    activeHeadphone = s;
                } else {
                    it.remove();
                    toDispose.add(s);
                }
            } else {
                // Anti-double-echo on client too if headphone stream is active for the same host
                if (heldActiveHost != null && heldActiveHost.equals(s.hostUuid)) {
                    toStopAlOnly.add(s);
                    continue;
                }
                if (s.portableSelf) {
                    s.lastDistSq = 0.0D;
                } else {
                    double dx = px - (s.spkX + 0.5D);
                    double dy = py - (s.spkY + 0.5D);
                    double dz = pz - (s.spkZ + 0.5D);
                    s.lastDistSq = dx * dx + dy * dy + dz * dz;
                }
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
                toStopAlOnly.add(activeSpeakers.get(i));
            }
            activeSpeakers = activeSpeakers.subList(0, MAX_SPEAKER_SOURCES);
        }

        // Singleplayer zero-copy AudioLocalBridge drain-once fan-out per hostUuid completely OUTSIDE THREAD_SYNC!
        fanOutLocalDirectDownlinks(activeHeadphone, activeSpeakers, nowNanos);

        if (toDispose.isEmpty() && toStopAlOnly.isEmpty() && activeHeadphone == null && activeSpeakers.isEmpty()) {
            return;
        }

        // Compute MC volume levels (fixing Paulscode AL_LISTENER master double-scaling trap!)
        float masterVol = safeSoundLevel(mc, SoundCategory.MASTER);
        float blockVol = safeSoundLevel(mc, SoundCategory.BLOCKS);
        float mediaVol = safeSoundLevel(mc, SoundCategory.RECORDS);

        // Phase 2 (MINIMAL Paulscode THREAD_SYNC critical section): strictly OpenAL context probe,
        // handle deletion, and per-stream OpenAL queue/upload/play calls (preserves F3+S safety).
        Object threadSync = getPaulscodeThreadSync();
        if (threadSync != null) {
            synchronized (threadSync) {
                pumpOpenAlCriticalSectionLocked(
                    toDispose,
                    toStopAlOnly,
                    activeHeadphone,
                    activeSpeakers,
                    masterVol,
                    blockVol,
                    mediaVol);
            }
        } else {
            pumpOpenAlCriticalSectionLocked(
                toDispose,
                toStopAlOnly,
                activeHeadphone,
                activeSpeakers,
                masterVol,
                blockVol,
                mediaVol);
        }

        // Phase 3 (OUTSIDE THREAD_SYNC): release ring buffers & native Opus decoders without holding THREAD_SYNC
        for (int i = 0; i < toDispose.size(); i++) {
            toDispose.get(i)
                .disposeNonOpenAl();
        }
    }

    private static void pumpOpenAlCriticalSectionLocked(List<ClientStream> toDispose,
        List<ClientStream> toStopAlOnly, ClientStream activeHeadphone, List<ClientStream> activeSpeakers,
        float masterVol, float blockVol, float mediaVol) {
        long curCtxHandle = probeCurrentOpenAlContextHandleLocked();
        boolean alOk = (curCtxHandle != 0L);
        int reloadEpoch = CONTEXT_RELOAD_EPOCH.get();

        // Reclaim OpenAL sources/buffers for streams removed by HARD_STOP / expiration
        for (int i = 0; i < toDispose.size(); i++) {
            ClientStream s = toDispose.get(i);
            s.disposeOpenAlOnly(isSafeToDeleteAl(alOk, curCtxHandle, reloadEpoch, s));
        }
        for (int i = 0; i < toStopAlOnly.size(); i++) {
            ClientStream s = toStopAlOnly.get(i);
            s.dropStaleOpenAlIdsAndStop(isSafeToDeleteAl(alOk, curCtxHandle, reloadEpoch, s));
        }
        if (!alOk) {
            return;
        }

        if (activeHeadphone != null) {
            float gain = (masterVol <= 0.0f) ? 0.0f : clamp01(mediaVol * activeHeadphone.volume);
            activeHeadphone.pumpOpenAl(curCtxHandle, reloadEpoch, gain, 0.0f, 0.0f, 0.0f);
        }
        for (int i = 0; i < activeSpeakers.size(); i++) {
            ClientStream spk = activeSpeakers.get(i);
            float att = spk.portableSelf ? 1.0f : computeSpeakerAttenuation((float) Math.sqrt(spk.lastDistSq), spk.maxRange);
            float gain = (masterVol <= 0.0f) ? 0.0f : clamp01(blockVol * spk.volume * att);
            spk.pumpOpenAl(curCtxHandle, reloadEpoch, gain, spk.spkX + 0.5f, spk.spkY + 0.5f, spk.spkZ + 0.5f);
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
            boolean allDraining = true;
            boolean anyDraining = false;
            for (int t = 0; t < targets.size(); t++) {
                if (targets.get(t).draining) {
                    anyDraining = true;
                } else {
                    allDraining = false;
                }
            }
            int maxChunks = anyDraining ? 12 : 8;
            int drained = 0;
            while (drained < maxChunks && direct.availableFrames() >= FRAME_SAMPLES) {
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
            // Drain final partial < 960-frame tail when all targets for this host are draining
            if (allDraining && drained < maxChunks) {
                int rem = direct.availableFrames();
                if (rem > 0 && rem < FRAME_SAMPLES) {
                    int got = direct.readFrames(stereoScratch, 0, rem);
                    if (got > 0) {
                        for (int t = 0; t < targets.size(); t++) {
                            targets.get(t)
                                .pushLocalDirectStereoFrames(stereoScratch, got, nowNanos);
                        }
                    }
                }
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
        final boolean portableSelf;
        volatile int spkX;
        volatile int spkY;
        volatile int spkZ;
        final int outChannels; // 2 for Headphones, 1 for 3D Speaker / Portable Speaker

        volatile float maxRange = 24.0f;
        volatile float volume = 1.0f;
        volatile boolean localDirect;
        volatile long lastActivityNanos = System.nanoTime();
        volatile long lastAudioDataNanos = System.nanoTime();
        volatile boolean closed;
        volatile boolean draining;
        volatile long drainStartNanos;
        double lastDistSq;

        // Decoded PCM ring buffer (48 kHz, outChannels)
        private final AudioDirectRingBuffer pcmQueue;
        private final Object decodeLock = new Object();
        private long opusDecHandle;
        private int opusDecChannels;
        private int lastEpoch = -1;
        private int lastSeq = -1;
        private long plcFramesInjected;
        // Strictly Netty-thread decode scratch buffers (guarded by decodeLock)
        private final short[] decScratch = new short[FRAME_SAMPLES * 2];
        private final short[] decodeMonoScratch = new short[FRAME_SAMPLES];
        private final short[] decodeStereoScratch = new short[FRAME_SAMPLES * 2];
        // Strictly pump-thread scratch buffers (never touched by Netty thread)
        private final short[] pumpMonoScratch = new short[FRAME_SAMPLES];
        private final short[] localReadScratch = new short[FRAME_SAMPLES * 2];

        // OpenAL resources & playback controller (owned strictly by pump thread)
        private final AudioPlaybackBufferController playbackController;
        private long boundContextHandle;
        private int boundReloadEpoch = -1;
        private int alSource;
        private int[] alBuffers;
        private final List<Integer> freeBuffers = new ArrayList<Integer>(BUFFERS_PER_STREAM);
        private int consecutivePlayFailures;
        private float lastAppliedPitch = 1.0f;
        private final ByteBuffer uploadBuf;
        private final IntBuffer singleIntBuf = allocateDirectIntBuffer(1);

        ClientStream(String key, UUID hostUuid, boolean headphoneMode, boolean portableSelf, int spkX, int spkY,
            int spkZ) {
            this.key = key;
            this.hostUuid = hostUuid;
            this.headphoneMode = headphoneMode;
            this.portableSelf = portableSelf;
            this.spkX = spkX;
            this.spkY = spkY;
            this.spkZ = spkZ;
            this.outChannels = headphoneMode ? 2 : 1;
            this.playbackController = new AudioPlaybackBufferController(this.outChannels);
            this.pcmQueue = new AudioDirectRingBuffer(
                AudioDirectRingBuffer.DEFAULT_CAPACITY_FRAMES,
                this.outChannels,
                AudioDirectRingBuffer.OverrunPolicy.DROP_OLDEST);
            this.uploadBuf = ByteBuffer.allocateDirect(FRAME_SAMPLES * this.outChannels * 2)
                .order(ByteOrder.nativeOrder());
        }

        void markForClose() {
            this.closed = true;
            this.draining = false;
        }

        long getPlcFramesInjected() {
            synchronized (decodeLock) {
                return plcFramesInjected;
            }
        }

        void markDraining(long nowNanos, int epoch, int seq) {
            synchronized (decodeLock) {
                if (!this.closed) {
                    // Sync lastSeq with the SILENCE_END packet's sequence number so resuming audio
                    // within the 600 ms drain window never misinterprets the gap as packet loss.
                    if (epoch == this.lastEpoch && seq > this.lastSeq) {
                        this.lastSeq = seq;
                    } else if (this.lastEpoch < 0) {
                        this.lastEpoch = epoch;
                        this.lastSeq = seq;
                    }
                    if (!this.draining) {
                        this.drainStartNanos = nowNanos;
                        this.draining = true;
                    }
                    this.lastActivityNanos = nowNanos;
                }
            }
        }

        boolean updateFromPacket(PacketAudioStream pkt) {
            synchronized (decodeLock) {
                if (closed) {
                    return false;
                }
                this.draining = false;
                this.drainStartNanos = 0L;
                long nowNanos = System.nanoTime();
                this.lastActivityNanos = nowNanos;
                this.lastAudioDataNanos = nowNanos;
                this.spkX = pkt.spkX;
                this.spkY = pkt.spkY;
                this.spkZ = pkt.spkZ;
                this.maxRange = (pkt.maxRange > 0.0f) ? pkt.maxRange : 24.0f;
                this.volume = Math.max(0.0f, Math.min(2.0f, pkt.volume));
                boolean isLocal = (pkt.flags & AudioPackets.STREAM_FLAG_LOCAL_DIRECT) != 0
                    && !OcRiscVConfig.audioForceNetworkCodecInSingleplayer;
                this.localDirect = isLocal;
                if (isLocal || pkt.frames == null || pkt.frames.length == 0) {
                    return true;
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
                                plcFramesInjected++;
                            }
                        } else {
                            ImaAdpcmCodec.decodeSilence(decScratch, 0, FRAME_SAMPLES, pktChannels);
                            pushDecodedPcmLocked(decScratch, FRAME_SAMPLES, pktChannels);
                            plcFramesInjected++;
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
                return true;
            }
        }

        private void pushDecodedPcmLocked(short[] pcm, int frames, int srcChannels) {
            if (srcChannels == outChannels) {
                pcmQueue.writeFrames(pcm, 0, frames);
            } else if (srcChannels == 2 && outChannels == 1) {
                for (int i = 0; i < frames; i++) {
                    decodeMonoScratch[i] = (short) ((pcm[i * 2] + pcm[i * 2 + 1]) >> 1);
                }
                pcmQueue.writeFrames(decodeMonoScratch, 0, frames);
            } else {
                // 1 -> 2 upmix using dedicated Netty decode scratch
                for (int i = 0; i < frames; i++) {
                    decodeStereoScratch[i * 2] = pcm[i];
                    decodeStereoScratch[i * 2 + 1] = pcm[i];
                }
                pcmQueue.writeFrames(decodeStereoScratch, 0, frames);
            }
        }

        void dropStaleOpenAlIdsWithoutDelete() {
            boundContextHandle = 0L;
            boundReloadEpoch = -1;
            alSource = 0;
            alBuffers = null;
            freeBuffers.clear();
            consecutivePlayFailures = 0;
            playbackController.reset();
            lastAppliedPitch = 1.0f;
        }

        void dropStaleOpenAlIdsAndStop(boolean safeDelete) {
            if (safeDelete && alSource != 0) {
                try {
                    AL10.alSourceStop(alSource);
                    AL10.alSourcei(alSource, AL10.AL_BUFFER, 0);
                    AL10.alDeleteSources(alSource);
                    if (alBuffers != null) {
                        IntBuffer bufIds = allocateDirectIntBuffer(alBuffers.length);
                        bufIds.put(alBuffers);
                        bufIds.flip();
                        AL10.alDeleteBuffers(bufIds);
                    }
                } catch (Throwable ignored) {}
            }
            dropStaleOpenAlIdsWithoutDelete();
        }

        void disposeOpenAlOnly(boolean safeDeleteOpenAl) {
            closed = true;
            draining = false;
            dropStaleOpenAlIdsAndStop(safeDeleteOpenAl);
        }

        void disposeNonOpenAl() {
            closed = true;
            draining = false;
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
                    pumpMonoScratch[i] = (short) ((stereoPcm[i * 2] + stereoPcm[i * 2 + 1]) >> 1);
                }
                pcmQueue.writeFrames(pumpMonoScratch, 0, frames);
            }
            lastActivityNanos = nowNanos;
            lastAudioDataNanos = nowNanos;
        }

        private boolean hasLocalBridgeFramesRemaining() {
            if (!localDirect) {
                return false;
            }
            AudioDirectRingBuffer direct = AudioLocalBridge.getDownlink(hostUuid);
            return direct != null && direct.isActive() && direct.availableFrames() > 0;
        }

        /**
         * Pumps OpenAL buffers for this stream. Keeps the OpenAL source &amp; buffers warm across
         * graceful {@code draining} pauses until {@link #STREAM_IDLE_TIMEOUT_NANOS} expires.
         */
        void pumpOpenAl(long curCtxHandle, int reloadEpoch, float gain, float x, float y, float z) {
            // 1. F3+S OpenAL context-reload & lwjgl3ify handle check: drop stale IDs WITHOUT deleting on new context!
            if (alSource != 0
                && !isSameContextHandle(boundContextHandle, boundReloadEpoch, curCtxHandle, reloadEpoch)) {
                dropStaleOpenAlIdsWithoutDelete();
            }

            // 1b. Self-healing OpenAL source validity check: even if CONTEXT_RELOAD_EPOCH didn't change
            //     (e.g. allocator pointer reuse or Paulscode/SoundPhysics invalidating a source), detect
            //     dead source IDs immediately and recreate cleanly instead of staying silent until Refresh Audio!
            if (alSource != 0) {
                clearStaleAlErrors();
                if (!AL10.alIsSource(alSource) || AL10.alGetError() != AL10.AL_NO_ERROR) {
                    dropStaleOpenAlIdsWithoutDelete();
                }
            }

            // If draining with nothing ever created and zero frames left to play, wait idle without genSources
            if (alSource == 0 && draining && pcmQueue.availableFrames() == 0 && !hasLocalBridgeFramesRemaining()) {
                return;
            }

            // 2. Lazily create (or retry after transient failure / F3+S / auto-heal) OpenAL source + 24 buffers
            if (alSource == 0) {
                clearStaleAlErrors();
                int src = AL10.alGenSources();
                int srcErr = AL10.alGetError();
                if (srcErr != AL10.AL_NO_ERROR || src == 0) {
                    if (src != 0) {
                        try {
                            AL10.alDeleteSources(src);
                        } catch (Throwable ignored) {}
                    }
                    logAlGenWarningOnce("alGenSources", srcErr, src);
                    return;
                }
                clearStaleAlErrors();
                IntBuffer genBufs = allocateDirectIntBuffer(BUFFERS_PER_STREAM);
                AL10.alGenBuffers(genBufs);
                int bufErr = AL10.alGetError();
                if (bufErr != AL10.AL_NO_ERROR) {
                    try {
                        AL10.alDeleteSources(src);
                    } catch (Throwable ignored) {}
                    logAlGenWarningOnce("alGenBuffers", bufErr, src);
                    return;
                }
                alSource = src;
                alBuffers = new int[BUFFERS_PER_STREAM];
                freeBuffers.clear();
                for (int i = 0; i < BUFFERS_PER_STREAM; i++) {
                    alBuffers[i] = genBufs.get(i);
                    freeBuffers.add(Integer.valueOf(alBuffers[i]));
                }
                boundContextHandle = curCtxHandle;
                boundReloadEpoch = reloadEpoch;
                consecutivePlayFailures = 0;
                playbackController.reset();
                lastAppliedPitch = 1.0f;

                boolean relativeToListener = headphoneMode || portableSelf;
                AL10.alSourcef(alSource, AL10.AL_PITCH, 1.0f);
                AL10.alSourcef(alSource, AL10.AL_ROLLOFF_FACTOR, 0.0f);
                AL10.alSourcei(alSource, AL10.AL_LOOPING, AL10.AL_FALSE);
                AL10.alSourcei(alSource, AL10.AL_SOURCE_RELATIVE, relativeToListener ? AL10.AL_TRUE : AL10.AL_FALSE);
            }

            // 4. Update gain & spatial coordinates
            AL10.alSourcef(alSource, AL10.AL_GAIN, gain);
            if (headphoneMode || portableSelf) {
                AL10.alSource3f(alSource, AL10.AL_POSITION, 0.0f, 0.0f, 0.0f);
            } else {
                AL10.alSource3f(alSource, AL10.AL_POSITION, x, y, z);
            }

            // 5. Reclaim processed OpenAL buffers (defensively zeroing singleIntBuf & verifying AL error)
            clearStaleAlErrors();
            int processed = AL10.alGetSourcei(alSource, AL10.AL_BUFFERS_PROCESSED);
            boolean alFailed = (AL10.alGetError() != AL10.AL_NO_ERROR);
            while (!alFailed && processed > 0) {
                singleIntBuf.clear();
                singleIntBuf.put(0, 0);
                AL10.alSourceUnqueueBuffers(alSource, singleIntBuf);
                if (AL10.alGetError() != AL10.AL_NO_ERROR) {
                    alFailed = true;
                    break;
                }
                int id = singleIntBuf.get(0);
                if (id != 0) {
                    freeBuffers.add(Integer.valueOf(id));
                }
                processed--;
            }

            // 5b. Query queue & state and verify buffer-accounting invariant (self-heal on drift/AL error)
            int queued = alFailed ? -1 : AL10.alGetSourcei(alSource, AL10.AL_BUFFERS_QUEUED);
            int state = alFailed ? 0 : AL10.alGetSourcei(alSource, AL10.AL_SOURCE_STATE);
            if (alFailed || AL10.alGetError() != AL10.AL_NO_ERROR
                || AudioPlaybackBufferController.shouldAutoHealOpenAlSource(
                    AL10.alIsSource(alSource),
                    queued,
                    freeBuffers.size(),
                    BUFFERS_PER_STREAM,
                    consecutivePlayFailures)) {
                dropStaleOpenAlIdsAndStop(AL10.alIsSource(alSource));
                return;
            }

            // Auto-drain short trailing bursts (< prebuffer) if no new audio packet arrived for >= 250 ms
            long elapsedSinceAudio = System.nanoTime() - lastAudioDataNanos;
            boolean effectiveDraining = draining || AudioPlaybackBufferController.shouldAutoDrainStaleTail(
                state == AL10.AL_PLAYING,
                draining,
                queued,
                pcmQueue.availableFrames(),
                elapsedSinceAudio);

            // Detect underrun BEFORE uploading fresh buffers so active AL_STOPPED transitions
            // reset startedPlaying=false, arm a 3 ms cosine fade-in, and re-prebuffer cleanly!
            playbackController.onSourceStateObserved(state == AL10.AL_PLAYING, effectiveDraining, queued);

            // 6. Extreme overrun protection (> 400 ms backlog) via smooth 5 ms overlap-add crossfade
            //    instead of violent mid-waveform pcmQueue.clear()
            playbackController.trimExtremeOverrunIfNeeded(pcmQueue, queued, localDirect, effectiveDraining);

            // 7. Queue fresh 20 ms buffers (and draining partial tail with 3 ms cosine fade-out)
            int alFormat = headphoneMode ? AL10.AL_FORMAT_STEREO16 : AL10.AL_FORMAT_MONO16;
            short[] frameOut = headphoneMode ? localReadScratch : pumpMonoScratch;
            while (!freeBuffers.isEmpty() && queued < MAX_QUEUED_BUFFERS) {
                int ready = playbackController.prepareNextBuffer(pcmQueue, frameOut, queued, effectiveDraining);
                if (ready <= 0) {
                    break;
                }
                if (!uploadBufferToOpenAl(frameOut, ready, alFormat)) {
                    // Immediate OpenAL self-heal if buffer upload/queue fails (no leaked buffer IDs!)
                    dropStaleOpenAlIdsAndStop(AL10.alIsSource(alSource));
                    return;
                }
                queued++;
            }

            // 8. Start/re-prebuffer resume once target cushion reached (or immediately when draining)
            if (playbackController.shouldStartOrResumePlayback(
                state == AL10.AL_PLAYING,
                effectiveDraining,
                queued,
                localDirect)) {
                clearStaleAlErrors();
                AL10.alSourcePlay(alSource);
                int playErr = AL10.alGetError();
                int postState = (playErr == AL10.AL_NO_ERROR) ? AL10.alGetSourcei(alSource, AL10.AL_SOURCE_STATE) : 0;
                if (playErr != AL10.AL_NO_ERROR || postState != AL10.AL_PLAYING) {
                    consecutivePlayFailures++;
                    if (consecutivePlayFailures >= AudioPlaybackBufferController.MAX_CONSECUTIVE_PLAY_FAILURES) {
                        logAlGenWarningOnce("alSourcePlay", playErr, alSource);
                        dropStaleOpenAlIdsAndStop(AL10.alIsSource(alSource));
                        return;
                    }
                    state = postState;
                } else {
                    consecutivePlayFailures = 0;
                    state = AL10.AL_PLAYING;
                }
            } else if (state == AL10.AL_PLAYING) {
                consecutivePlayFailures = 0;
            }

            // 8b. Gentle micro-pitch rate matching [0.992f, 1.008f] to absorb ±200+ ppm clock drift
            float pitch = playbackController.updateMicroPitch(
                queued,
                pcmQueue.availableFrames(),
                localDirect,
                effectiveDraining,
                state == AL10.AL_PLAYING);
            if (Math.abs(pitch - lastAppliedPitch) >= 1.0e-4f) {
                AL10.alSourcef(alSource, AL10.AL_PITCH, pitch);
                lastAppliedPitch = pitch;
            }

            // 9. Graceful drain: once every frame is played and unqueued, stop cleanly while keeping
            //    the OpenAL source & buffers alive until STREAM_IDLE_TIMEOUT_NANOS (1.5 s) expires.
            if (draining && !hasLocalBridgeFramesRemaining() && pcmQueue.availableFrames() == 0 && queued == 0
                && state == AL10.AL_PLAYING) {
                AL10.alSourceStop(alSource);
            }
        }

        private boolean uploadBufferToOpenAl(short[] frameOut, int frames, int alFormat) {
            int bufId = freeBuffers.remove(freeBuffers.size() - 1)
                .intValue();
            uploadBuf.clear();
            int sampleCount = frames * outChannels;
            for (int i = 0; i < sampleCount; i++) {
                uploadBuf.putShort(frameOut[i]);
            }
            uploadBuf.flip();
            clearStaleAlErrors();
            AL10.alBufferData(bufId, alFormat, uploadBuf, AudioHostChannel.CANONICAL_SAMPLE_RATE);
            int bufErr = AL10.alGetError();
            if (bufErr != AL10.AL_NO_ERROR) {
                freeBuffers.add(Integer.valueOf(bufId));
                logAlGenWarningOnce("alBufferData", bufErr, alSource);
                return false;
            }
            AL10.alSourceQueueBuffers(alSource, bufId);
            int qErr = AL10.alGetError();
            if (qErr != AL10.AL_NO_ERROR) {
                freeBuffers.add(Integer.valueOf(bufId));
                logAlGenWarningOnce("alSourceQueueBuffers", qErr, alSource);
                return false;
            }
            return true;
        }
    }

    private static IntBuffer allocateDirectIntBuffer(int count) {
        return ByteBuffer.allocateDirect(count * 4)
            .order(ByteOrder.nativeOrder())
            .asIntBuffer();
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
