package com.ocriscv.audio;

import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

import com.ocriscv.OcRiscVMod;
import com.ocriscv.optical.net.OcRiscVNetwork;

import cpw.mods.fml.common.network.simpleimpl.SimpleNetworkWrapper;
import cpw.mods.fml.relauncher.Side;

/**
 * Network packet IDs, codec/flag constants, anti-DoS payload caps, and Netty-to-server-tick task
 * marshalling for the Full-Duplex Virtual Audio Subsystem.
 *
 * <p>
 * Registered on {@link OcRiscVNetwork#INSTANCE} at discriminator IDs {@code 15, 16, 17, 18}
 * (immediately following Data Eraser IDs {@code 13, 14}). Strictly dedicated-server safe.
 */
public final class AudioPackets {

    public static final int PACKET_ID_STREAM = 15;
    public static final int PACKET_ID_MIC_UPLINK = 16;
    public static final int PACKET_ID_MIC_CONTROL = 17;
    public static final int PACKET_ID_CLIENT_STATE = 18;

    // Codec identifiers
    public static final byte CODEC_PCM = 0;
    public static final byte CODEC_OPUS = 1;
    public static final byte CODEC_ADPCM = 2;

    // Downlink stream modes
    public static final byte MODE_SPEAKER = 0;
    public static final byte MODE_HEADPHONES = 1;
    public static final byte MODE_PORTABLE_SPEAKER = 2;

    // PacketAudioStream flags
    public static final byte STREAM_FLAG_SILENCE_END = 1 << 0;
    public static final byte STREAM_FLAG_LOCAL_DIRECT = 1 << 1;
    public static final byte STREAM_FLAG_HARD_STOP = 1 << 2;
    public static final byte STREAM_FLAG_PORTABLE_SELF = 1 << 3;

    // PacketAudioMicUplink flags
    public static final byte MIC_FLAG_HEADSET = 1 << 0;
    public static final byte MIC_FLAG_ROOM = 1 << 1;
    public static final byte MIC_FLAG_TALK_END = 1 << 2;

    // PacketAudioMicControl flags
    public static final byte CTRL_FLAG_HEADSET_CAPTURE = 1 << 0;
    public static final byte CTRL_FLAG_ROOM_CAPTURE = 1 << 1;
    public static final byte CTRL_FLAG_LOCAL_DIRECT = 1 << 2;

    // PacketAudioClientState flags
    public static final byte CLIENT_FLAG_OPUS_CAPABLE = 1 << 0;
    public static final byte CLIENT_FLAG_ROOM_MIC_ARMED = 1 << 1;
    public static final byte CLIENT_FLAG_TOGGLE_HEADSET_MIC = 1 << 2;

    // Hard anti-DoS payload & rate caps
    public static final int MAX_STREAM_PAYLOAD_BYTES = 4096;
    public static final int MAX_MIC_UPLINK_PAYLOAD_BYTES = 2048;
    public static final int MAX_FRAMES_PER_PACKET = 4;
    public static final int MAX_MIC_UPLINK_PACKETS_PER_SEC = 60;

    private static final int MAX_PENDING_SERVER_TASKS = 4096;
    private static final ConcurrentLinkedQueue<Runnable> PENDING_SERVER_TASKS = new ConcurrentLinkedQueue<Runnable>();
    private static final AtomicInteger PENDING_SERVER_TASK_COUNT = new AtomicInteger();

    private static boolean registered;
    private static SimpleNetworkWrapper activeChannel;

    private AudioPackets() {}

    public static void registerMessages(SimpleNetworkWrapper channel) {
        if (channel == null) {
            return;
        }
        activeChannel = channel;
        if (registered) {
            return;
        }
        registered = true;
        channel.registerMessage(
            PacketAudioStream.Handler.class,
            PacketAudioStream.class,
            PACKET_ID_STREAM,
            Side.CLIENT);
        channel.registerMessage(
            PacketAudioMicUplink.Handler.class,
            PacketAudioMicUplink.class,
            PACKET_ID_MIC_UPLINK,
            Side.SERVER);
        channel.registerMessage(
            PacketAudioMicControl.Handler.class,
            PacketAudioMicControl.class,
            PACKET_ID_MIC_CONTROL,
            Side.CLIENT);
        channel.registerMessage(
            PacketAudioClientState.Handler.class,
            PacketAudioClientState.class,
            PACKET_ID_CLIENT_STATE,
            Side.SERVER);
    }

    public static SimpleNetworkWrapper getChannel() {
        return activeChannel != null ? activeChannel : OcRiscVNetwork.INSTANCE;
    }

    public static boolean enqueueServerTask(Runnable task) {
        if (task == null) {
            return false;
        }
        int cur = PENDING_SERVER_TASK_COUNT.get();
        while (cur < MAX_PENDING_SERVER_TASKS) {
            if (PENDING_SERVER_TASK_COUNT.compareAndSet(cur, cur + 1)) {
                PENDING_SERVER_TASKS.add(task);
                return true;
            }
            cur = PENDING_SERVER_TASK_COUNT.get();
        }
        return false;
    }

    public static int drainServerTasks() {
        int executed = 0;
        Runnable task;
        while ((task = PENDING_SERVER_TASKS.poll()) != null) {
            PENDING_SERVER_TASK_COUNT.decrementAndGet();
            try {
                task.run();
            } catch (Throwable t) {
                OcRiscVMod.LOG.warn("Error executing queued audio server packet task", t);
            }
            executed++;
        }
        return executed;
    }

    public static void clearServerTasks() {
        while (PENDING_SERVER_TASKS.poll() != null) {
            PENDING_SERVER_TASK_COUNT.decrementAndGet();
        }
        PENDING_SERVER_TASK_COUNT.set(0);
    }
}
