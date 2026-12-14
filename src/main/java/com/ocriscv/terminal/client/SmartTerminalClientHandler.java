package com.ocriscv.terminal.client;

import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

import net.minecraft.client.Minecraft;
import net.minecraft.item.ItemStack;
import net.minecraft.util.IIcon;
import net.minecraftforge.client.event.TextureStitchEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.world.WorldEvent;

import com.ocriscv.terminal.ItemSmartTerminalServer;
import com.ocriscv.terminal.PacketSmartTerminalFrame;
import com.ocriscv.terminal.PacketSmartTerminalOpen;

import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.TickEvent;
import cpw.mods.fml.common.network.FMLNetworkEvent;
import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;
import li.cil.oc.api.event.RackMountableRenderEvent;

/**
 * Strictly client-side handler marshalling incoming {@link PacketSmartTerminalOpen} and
 * {@link PacketSmartTerminalFrame} packets onto the Minecraft client tick/render thread, managing
 * anti-trap cleanup on world unload/disconnect, and rendering the {@code SmartTerminalServer}
 * front faceplate inside OpenComputers Server Racks.
 *
 * <p>
 * Never loaded on dedicated servers ({@code @SideOnly(Side.CLIENT)}).
 */
@SideOnly(Side.CLIENT)
public final class SmartTerminalClientHandler {

    private static final int MAX_PENDING_OPEN = 64;
    private static final int MAX_PENDING_FRAMES = 4096;

    private static final ConcurrentLinkedQueue<PacketSmartTerminalOpen> PENDING_OPEN = new ConcurrentLinkedQueue<PacketSmartTerminalOpen>();
    private static final AtomicInteger PENDING_OPEN_COUNT = new AtomicInteger();

    private static final ConcurrentLinkedQueue<PacketSmartTerminalFrame> PENDING_FRAMES = new ConcurrentLinkedQueue<PacketSmartTerminalFrame>();
    private static final AtomicInteger PENDING_FRAME_COUNT = new AtomicInteger();

    private static boolean registered;
    private static IIcon rackFrontIcon;
    private static volatile boolean pendingDisconnectCleanup;

    private SmartTerminalClientHandler() {}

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
    }

    public static void handleOpenPacket(PacketSmartTerminalOpen packet) {
        if (packet == null || !packet.isValid()) {
            return;
        }
        while (PENDING_OPEN_COUNT.get() >= MAX_PENDING_OPEN) {
            if (PENDING_OPEN.poll() != null) {
                PENDING_OPEN_COUNT.decrementAndGet();
            } else {
                break;
            }
        }
        PENDING_OPEN.add(packet);
        PENDING_OPEN_COUNT.incrementAndGet();
    }

    public static void handleFramePacket(PacketSmartTerminalFrame packet) {
        if (packet == null || !packet.isValid()) {
            return;
        }
        while (PENDING_FRAME_COUNT.get() >= MAX_PENDING_FRAMES) {
            if (PENDING_FRAMES.poll() != null) {
                PENDING_FRAME_COUNT.decrementAndGet();
            } else {
                break;
            }
        }
        PENDING_FRAMES.add(packet);
        PENDING_FRAME_COUNT.incrementAndGet();
    }

    public static void drainPendingPackets() {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null) {
            return;
        }
        PacketSmartTerminalOpen openPkt;
        while ((openPkt = PENDING_OPEN.poll()) != null) {
            PENDING_OPEN_COUNT.decrementAndGet();
            applyOpenPacket(mc, openPkt);
        }

        long nowNanos = System.nanoTime();
        PacketSmartTerminalFrame framePkt;
        while ((framePkt = PENDING_FRAMES.poll()) != null) {
            PENDING_FRAME_COUNT.decrementAndGet();
            if (mc.currentScreen instanceof GuiSmartTerminal) {
                GuiSmartTerminal gui = (GuiSmartTerminal) mc.currentScreen;
                if (gui.getSessionId() == framePkt.getSessionId()) {
                    gui.applyFramePacket(framePkt, nowNanos);
                }
            }
        }
    }

    private static void applyOpenPacket(Minecraft mc, PacketSmartTerminalOpen pkt) {
        if (pkt.isOpen()) {
            if (mc.theWorld == null || mc.thePlayer == null) {
                return;
            }
            if (mc.currentScreen instanceof GuiSmartTerminal) {
                GuiSmartTerminal current = (GuiSmartTerminal) mc.currentScreen;
                if (current.getSessionId() == pkt.getSessionId()) {
                    current.applyOpenStateUpdate(pkt);
                    return;
                }
                current.markClosedByServer();
                current.forceReleaseCapture();
            }
            mc.displayGuiScreen(new GuiSmartTerminal(pkt));
        } else {
            if (mc.currentScreen instanceof GuiSmartTerminal) {
                GuiSmartTerminal current = (GuiSmartTerminal) mc.currentScreen;
                if (pkt.getSessionId() == 0 || current.getSessionId() == pkt.getSessionId()) {
                    current.markClosedByServer();
                    current.forceReleaseCapture();
                    mc.displayGuiScreen(null);
                }
            }
        }
    }

    public static void forceReleaseActiveGuiCapture() {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc != null && mc.currentScreen instanceof GuiSmartTerminal) {
            GuiSmartTerminal gui = (GuiSmartTerminal) mc.currentScreen;
            gui.markClosedByServer();
            gui.forceReleaseCapture();
        }
    }

    private static void clearQueuesAndRelease() {
        pendingDisconnectCleanup = false;
        forceReleaseActiveGuiCapture();
        Minecraft mc = Minecraft.getMinecraft();
        if (mc != null && mc.currentScreen instanceof GuiSmartTerminal) {
            // Invoke displayGuiScreen(null) on client thread so GuiSmartTerminal.onGuiClosed()
            // disposes its OpenGL texture & native H.264 decoder with zero leaks on world unload
            // or server disconnect.
            mc.displayGuiScreen(null);
        }
        while (PENDING_OPEN.poll() != null) {
            PENDING_OPEN_COUNT.decrementAndGet();
        }
        PENDING_OPEN_COUNT.set(0);
        while (PENDING_FRAMES.poll() != null) {
            PENDING_FRAME_COUNT.decrementAndGet();
        }
        PENDING_FRAME_COUNT.set(0);
    }

    @SideOnly(Side.CLIENT)
    public static final class ClientHooks {

        @SubscribeEvent
        public void onTextureStitch(TextureStitchEvent.Pre event) {
            if (event != null && event.map != null && event.map.getTextureType() == 0) {
                rackFrontIcon = event.map.registerIcon("ocriscv:screen_t4_front");
            }
        }

        @SubscribeEvent
        public void onRackMountableBlockRender(RackMountableRenderEvent.Block event) {
            if (event == null || event.rack == null || rackFrontIcon == null) {
                return;
            }
            if (event.mountable < 0 || event.mountable >= event.rack.getSizeInventory()) {
                return;
            }
            ItemStack stack = event.rack.getStackInSlot(event.mountable);
            if (stack != null && stack.getItem() instanceof ItemSmartTerminalServer) {
                event.setFrontTextureOverride(rackFrontIcon);
            }
        }

        @SubscribeEvent
        public void onWorldUnload(WorldEvent.Unload event) {
            if (event != null && event.world != null && event.world.isRemote) {
                clearQueuesAndRelease();
            }
        }

        @SubscribeEvent
        public void onClientDisconnect(FMLNetworkEvent.ClientDisconnectionFromServerEvent event) {
            // Netty thread: defer GL/GUI teardown safely to the Minecraft client main thread.
            pendingDisconnectCleanup = true;
        }

        @SubscribeEvent
        public void onClientTick(TickEvent.ClientTickEvent event) {
            if (event == null) {
                return;
            }
            if (pendingDisconnectCleanup) {
                clearQueuesAndRelease();
                return;
            }
            if (event.phase == TickEvent.Phase.START) {
                drainPendingPackets();
                return;
            }
            if (event.phase == TickEvent.Phase.END) {
                drainPendingPackets();
                Minecraft mc = Minecraft.getMinecraft();
                if (mc == null || mc.theWorld == null) {
                    if (!PENDING_OPEN.isEmpty() || !PENDING_FRAMES.isEmpty()
                        || (mc != null && mc.currentScreen instanceof GuiSmartTerminal)) {
                        clearQueuesAndRelease();
                    }
                }
            }
        }
    }
}
