package com.ocriscv.audio;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Pure-Java, dedicated-server-safe same-JVM registry linking integrated-server audio sources and
 * mixers to local singleplayer audio players and microphones via {@link AudioDirectRingBuffer}.
 *
 * <p>
 * Keyed strictly by immutable {@link UUID} values ({@code audioNodeUuid} / listener headphone
 * {@code UUID} for downlinks, {@code playerUuid} for microphone uplinks) with zero references to
 * {@code World}, {@code TileEntity}, player entities, or client-only audio classes so world unloads
 * can never leak instances.
 *
 * <p>
 * Call {@link #clearAll()} from {@code FMLServerAboutToStartEvent} and
 * {@code FMLServerStoppedEvent} lifecycle hooks.
 */
public final class AudioLocalBridge {

    private static final ConcurrentHashMap<UUID, AudioDirectRingBuffer> DOWNLINKS = new ConcurrentHashMap<UUID, AudioDirectRingBuffer>();
    private static final ConcurrentHashMap<UUID, AudioDirectRingBuffer> UPLINKS = new ConcurrentHashMap<UUID, AudioDirectRingBuffer>();

    private AudioLocalBridge() {}

    /**
     * Returns (or lazily creates) a stereo 48 kHz direct downlink ring buffer for
     * {@code targetUuid} (an audio node UUID or per-player headphone UUID).
     */
    public static AudioDirectRingBuffer getOrCreateDownlink(UUID targetUuid) {
        return getOrCreateDownlink(targetUuid, AudioDirectRingBuffer.DEFAULT_CAPACITY_FRAMES, 2);
    }

    /**
     * Returns (or lazily creates) a direct downlink ring buffer with the specified channel count.
     */
    public static AudioDirectRingBuffer getOrCreateDownlink(UUID targetUuid, int channels) {
        return getOrCreateDownlink(targetUuid, AudioDirectRingBuffer.DEFAULT_CAPACITY_FRAMES, channels);
    }

    /**
     * Returns (or lazily creates) a direct downlink ring buffer with custom capacity and channels.
     */
    public static AudioDirectRingBuffer getOrCreateDownlink(UUID targetUuid, int capacityFrames, int channels) {
        if (targetUuid == null) {
            return null;
        }
        AudioDirectRingBuffer existing = DOWNLINKS.get(targetUuid);
        if (existing != null) {
            existing.activate();
            return existing;
        }
        AudioDirectRingBuffer created = new AudioDirectRingBuffer(
            capacityFrames,
            channels,
            AudioDirectRingBuffer.OverrunPolicy.DROP_OLDEST);
        AudioDirectRingBuffer race = DOWNLINKS.putIfAbsent(targetUuid, created);
        if (race != null) {
            race.activate();
            return race;
        }
        return created;
    }

    /**
     * Looks up an existing downlink ring buffer without creating one.
     */
    public static AudioDirectRingBuffer getDownlink(UUID targetUuid) {
        return (targetUuid == null) ? null : DOWNLINKS.get(targetUuid);
    }

    /**
     * Deactivates and removes the downlink ring buffer for {@code targetUuid}.
     */
    public static void removeDownlink(UUID targetUuid) {
        if (targetUuid == null) {
            return;
        }
        AudioDirectRingBuffer removed = DOWNLINKS.remove(targetUuid);
        if (removed != null) {
            removed.deactivate();
        }
    }

    public static int downlinkCount() {
        return DOWNLINKS.size();
    }

    /**
     * Returns (or lazily creates) a mono 48 kHz direct microphone uplink ring buffer for
     * {@code playerUuid}.
     */
    public static AudioDirectRingBuffer getOrCreateUplink(UUID playerUuid) {
        return getOrCreateUplink(playerUuid, AudioDirectRingBuffer.DEFAULT_CAPACITY_FRAMES, 1);
    }

    /**
     * Returns (or lazily creates) a direct microphone uplink ring buffer with the specified channel
     * count.
     */
    public static AudioDirectRingBuffer getOrCreateUplink(UUID playerUuid, int channels) {
        return getOrCreateUplink(playerUuid, AudioDirectRingBuffer.DEFAULT_CAPACITY_FRAMES, channels);
    }

    /**
     * Returns (or lazily creates) a direct microphone uplink ring buffer with custom capacity and
     * channels.
     */
    public static AudioDirectRingBuffer getOrCreateUplink(UUID playerUuid, int capacityFrames, int channels) {
        if (playerUuid == null) {
            return null;
        }
        AudioDirectRingBuffer existing = UPLINKS.get(playerUuid);
        if (existing != null) {
            existing.activate();
            return existing;
        }
        AudioDirectRingBuffer created = new AudioDirectRingBuffer(
            capacityFrames,
            channels,
            AudioDirectRingBuffer.OverrunPolicy.DROP_OLDEST);
        AudioDirectRingBuffer race = UPLINKS.putIfAbsent(playerUuid, created);
        if (race != null) {
            race.activate();
            return race;
        }
        return created;
    }

    /**
     * Looks up an existing microphone uplink ring buffer without creating one.
     */
    public static AudioDirectRingBuffer getUplink(UUID playerUuid) {
        return (playerUuid == null) ? null : UPLINKS.get(playerUuid);
    }

    /**
     * Deactivates and removes the microphone uplink ring buffer for {@code playerUuid}.
     */
    public static void removeUplink(UUID playerUuid) {
        if (playerUuid == null) {
            return;
        }
        AudioDirectRingBuffer removed = UPLINKS.remove(playerUuid);
        if (removed != null) {
            removed.deactivate();
        }
    }

    public static int uplinkCount() {
        return UPLINKS.size();
    }

    /**
     * Deactivates and clears all registered local downlink and uplink ring buffers. Intended for
     * {@code FMLServerAboutToStartEvent} and {@code FMLServerStoppedEvent}.
     */
    public static void clearAll() {
        for (AudioDirectRingBuffer ring : DOWNLINKS.values()) {
            if (ring != null) {
                ring.deactivate();
            }
        }
        DOWNLINKS.clear();
        for (AudioDirectRingBuffer ring : UPLINKS.values()) {
            if (ring != null) {
                ring.deactivate();
            }
        }
        UPLINKS.clear();
    }
}
