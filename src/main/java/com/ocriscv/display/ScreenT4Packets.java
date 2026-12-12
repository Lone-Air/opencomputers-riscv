package com.ocriscv.display;

import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

import com.ocriscv.OcRiscVMod;
import com.ocriscv.optical.net.OcRiscVNetwork;

import cpw.mods.fml.common.network.simpleimpl.SimpleNetworkWrapper;
import cpw.mods.fml.relauncher.Side;

/**
 * Network packet &amp; GUI registration constants for the Tier 4 TrueColor Screen
 * ({@code ocriscv:screen_t4}).
 */
public final class ScreenT4Packets {

    /** Forge GUI ID for {@link com.ocriscv.display.client.GuiScreenT4} (ID 1 is Optical Burner). */
    public static final int GUI_SCREEN_T4 = 2;

    /**
     * SimpleNetworkWrapper discriminator IDs (IDs 0,1 Optical Burner; 2..5 ScreenT4; 6,7 Disc Maker;
     * 8 Clipboard; 9,10 ScreenT4 Stream V3; 11,12 reserved for Phase 2 Data Downloader).
     */
    public static final int PACKET_ID_TILE = 2;
    public static final int PACKET_ID_INPUT = 3;
    public static final int PACKET_ID_SYNC_REQ = 4;
    public static final int PACKET_ID_CONTROL = 5;
    public static final int PACKET_ID_CLIPBOARD = 8;
    public static final int PACKET_ID_STREAM_CHUNK = 9;
    public static final int PACKET_ID_STREAM_ACK = 10;

    /** Maximum queued Netty-to-server-tick tasks to guard against client packet floods. */
    private static final int MAX_PENDING_SERVER_TASKS = 4096;

    private static final ConcurrentLinkedQueue<Runnable> PENDING_SERVER_TASKS = new ConcurrentLinkedQueue<Runnable>();
    private static final AtomicInteger PENDING_SERVER_TASK_COUNT = new AtomicInteger();

    private static boolean registered;
    private static SimpleNetworkWrapper activeChannel;

    private ScreenT4Packets() {}

    /**
     * Enqueues a server-side packet action from the Netty IO thread for safe execution on the
     * Minecraft server tick thread (never mutating {@code WorldServer}, TileEntities, multiblock
     * topology, or OpenComputers networks from Netty IO threads).
     */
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

    /**
     * Drains and executes all queued server-thread packet tasks on the Minecraft server tick
     * thread.
     */
    public static int drainServerTasks() {
        int executed = 0;
        Runnable task;
        while ((task = PENDING_SERVER_TASKS.poll()) != null) {
            PENDING_SERVER_TASK_COUNT.decrementAndGet();
            try {
                task.run();
            } catch (Throwable t) {
                OcRiscVMod.LOG.warn("Error executing queued Tier 4 screen server packet task", t);
            }
            executed++;
        }
        return executed;
    }

    /** Returns the number of queued server-thread tasks awaiting tick drain. */
    public static int getPendingServerTaskCount() {
        return Math.max(0, PENDING_SERVER_TASK_COUNT.get());
    }

    /** Clears all queued server-thread tasks on server shutdown. */
    public static void clearServerTasks() {
        while (PENDING_SERVER_TASKS.poll() != null) {
            PENDING_SERVER_TASK_COUNT.decrementAndGet();
        }
        PENDING_SERVER_TASK_COUNT.set(0);
    }

    /**
     * Registers all Tier 4 Screen packets onto the mod's {@link SimpleNetworkWrapper} channel.
     */
    public static void registerMessages(SimpleNetworkWrapper channel) {
        if (channel == null) {
            return;
        }
        activeChannel = channel;
        if (registered) {
            return;
        }
        registered = true;
        channel
            .registerMessage(PacketScreenT4Tile.Handler.class, PacketScreenT4Tile.class, PACKET_ID_TILE, Side.CLIENT);
        channel.registerMessage(
            PacketScreenT4Input.Handler.class,
            PacketScreenT4Input.class,
            PACKET_ID_INPUT,
            Side.SERVER);
        channel.registerMessage(
            PacketScreenT4SyncRequest.Handler.class,
            PacketScreenT4SyncRequest.class,
            PACKET_ID_SYNC_REQ,
            Side.SERVER);
        channel.registerMessage(
            PacketScreenT4Control.Handler.class,
            PacketScreenT4Control.class,
            PACKET_ID_CONTROL,
            Side.SERVER);
        channel.registerMessage(
            PacketScreenT4Clipboard.Handler.class,
            PacketScreenT4Clipboard.class,
            PACKET_ID_CLIPBOARD,
            Side.SERVER);
        channel.registerMessage(
            PacketScreenT4StreamChunk.Handler.class,
            PacketScreenT4StreamChunk.class,
            PACKET_ID_STREAM_CHUNK,
            Side.CLIENT);
        channel.registerMessage(
            PacketScreenT4StreamAck.Handler.class,
            PacketScreenT4StreamAck.class,
            PACKET_ID_STREAM_ACK,
            Side.SERVER);
    }

    /**
     * Returns the registered network channel, falling back to {@link OcRiscVNetwork#INSTANCE}.
     */
    public static SimpleNetworkWrapper getChannel() {
        return activeChannel != null ? activeChannel : OcRiscVNetwork.INSTANCE;
    }
}
