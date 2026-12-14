package com.ocriscv.terminal;

import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

import com.ocriscv.OcRiscVMod;
import com.ocriscv.optical.net.OcRiscVNetwork;

import cpw.mods.fml.common.network.simpleimpl.SimpleNetworkWrapper;
import cpw.mods.fml.relauncher.Side;

/**
 * Network packet discriminators (IDs {@code 19..24}) and Netty-to-server-tick task marshalling
 * for the handheld Wireless Smart Terminal ({@code ocriscv:smart_terminal}) and Rack-mountable
 * Smart Terminal Server ({@code ocriscv:smart_terminal_server}).
 *
 * <p>
 * Registered on {@link OcRiscVNetwork#INSTANCE} immediately after {@code AudioPackets} (IDs
 * {@code 15..18}) with zero collisions against existing packet IDs {@code 0..18}. Strictly
 * dedicated-server safe.
 */
public final class SmartTerminalPackets {

    public static final int PACKET_ID_OPEN = 19;
    public static final int PACKET_ID_FRAME = 20;
    public static final int PACKET_ID_INPUT = 21;
    public static final int PACKET_ID_CONTROL = 22;
    public static final int PACKET_ID_CLIPBOARD = 23;
    public static final int PACKET_ID_ACK = 24;

    private static final int MAX_PENDING_SERVER_TASKS = 4096;
    private static final ConcurrentLinkedQueue<Runnable> PENDING_SERVER_TASKS = new ConcurrentLinkedQueue<Runnable>();
    private static final AtomicInteger PENDING_SERVER_TASK_COUNT = new AtomicInteger();

    private static boolean registered;
    private static SimpleNetworkWrapper activeChannel;

    private SmartTerminalPackets() {}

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
            PacketSmartTerminalOpen.Handler.class,
            PacketSmartTerminalOpen.class,
            PACKET_ID_OPEN,
            Side.CLIENT);
        channel.registerMessage(
            PacketSmartTerminalFrame.Handler.class,
            PacketSmartTerminalFrame.class,
            PACKET_ID_FRAME,
            Side.CLIENT);
        channel.registerMessage(
            PacketSmartTerminalInput.Handler.class,
            PacketSmartTerminalInput.class,
            PACKET_ID_INPUT,
            Side.SERVER);
        channel.registerMessage(
            PacketSmartTerminalControl.Handler.class,
            PacketSmartTerminalControl.class,
            PACKET_ID_CONTROL,
            Side.SERVER);
        channel.registerMessage(
            PacketSmartTerminalClipboard.Handler.class,
            PacketSmartTerminalClipboard.class,
            PACKET_ID_CLIPBOARD,
            Side.SERVER);
        channel.registerMessage(
            PacketSmartTerminalAck.Handler.class,
            PacketSmartTerminalAck.class,
            PACKET_ID_ACK,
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
                OcRiscVMod.LOG.warn("Error executing queued Smart Terminal server packet task", t);
            }
            executed++;
        }
        return executed;
    }

    public static int getPendingServerTaskCount() {
        return Math.max(0, PENDING_SERVER_TASK_COUNT.get());
    }

    public static void clearServerTasks() {
        while (PENDING_SERVER_TASKS.poll() != null) {
            PENDING_SERVER_TASK_COUNT.decrementAndGet();
        }
        PENDING_SERVER_TASK_COUNT.set(0);
    }
}
