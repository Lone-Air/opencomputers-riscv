package com.ocriscv.terminal;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.ChatComponentTranslation;
import net.minecraft.util.IChatComponent;
import net.minecraft.world.World;
import net.minecraft.world.WorldProvider;
import net.minecraft.world.WorldSettings;
import net.minecraft.world.chunk.IChunkProvider;
import net.minecraftforge.common.util.ForgeDirection;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.ocriscv.CommonProxy;
import com.ocriscv.OcRiscVConfig;
import com.ocriscv.audio.AudioPackets;
import com.ocriscv.display.GraphicsAcceleratorEnvironment;
import com.ocriscv.display.IScreenT4Host;
import com.ocriscv.display.PacketScreenT4Clipboard;
import com.ocriscv.display.PacketScreenT4Input;
import com.ocriscv.display.PacketScreenT4StreamAck;
import com.ocriscv.display.PacketScreenT4StreamChunk;
import com.ocriscv.display.ScreenT4Buffer;
import com.ocriscv.display.ScreenT4Packets;
import com.ocriscv.display.ScreenT4StreamCodec;
import com.ocriscv.display.TileEntityScreenT4;
import com.ocriscv.oc.RiscVArchitecture;
import com.ocriscv.optical.net.OcRiscVNetwork;
import com.ocriscv.storage.PacketDataEraserAction;
import com.ocriscv.storage.PacketDataEraserState;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import li.cil.oc.api.component.RackMountable;
import li.cil.oc.api.driver.item.Slot;
import li.cil.oc.api.internal.Rack;
import li.cil.oc.api.machine.Arguments;
import li.cil.oc.api.machine.ExecutionResult;
import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.machine.MachineHost;
import li.cil.oc.api.machine.Signal;
import li.cil.oc.api.network.Component;
import li.cil.oc.api.network.EnvironmentHost;
import li.cil.oc.api.network.ManagedEnvironment;
import li.cil.oc.api.network.Network;
import li.cil.oc.api.network.Node;
import li.cil.oc.api.util.Lifecycle;
import li.cil.oc.api.util.StateAware;

/**
 * Comprehensive unit &amp; integration test suite for Wave 2 Smart Terminal + Smart Terminal
 * Server ({@link SmartTerminalServer}, {@link ItemSmartTerminal}, {@link ItemSmartTerminalServer},
 * {@link DriverSmartTerminalServer}, {@link SmartTerminalManager}, {@link SmartTerminalPackets},
 * and {@link RiscVArchitecture} {@link IScreenT4Host} integration).
 */
public class SmartTerminalTest {

    private int savedSmartTerminalRange;
    private boolean savedForceNetworkCodec;

    @Before
    public void setUp() {
        savedSmartTerminalRange = OcRiscVConfig.smartTerminalRange;
        savedForceNetworkCodec = OcRiscVConfig.screenT4ForceNetworkCodecInSingleplayer;
        OcRiscVConfig.smartTerminalRange = OcRiscVConfig.DEFAULT_SMART_TERMINAL_RANGE;
        OcRiscVConfig.screenT4ForceNetworkCodecInSingleplayer = false;
        SmartTerminalManager.clearAll();
        SmartTerminalManager.setTestPacketSink(null);
        SmartTerminalManager.setTestChatSink(null);
        SmartTerminalManager.setIntegratedSingleplayerOverrideForTest(Boolean.FALSE);
    }

    @After
    public void tearDown() {
        SmartTerminalManager.clearAll();
        SmartTerminalManager.setTestPacketSink(null);
        SmartTerminalManager.setTestChatSink(null);
        SmartTerminalManager.setIntegratedSingleplayerOverrideForTest(null);
        OcRiscVConfig.smartTerminalRange = savedSmartTerminalRange;
        OcRiscVConfig.screenT4ForceNetworkCodecInSingleplayer = savedForceNetworkCodec;
    }

    // -------------------------------------------------------------------------
    // 1. SmartTerminalServer: RackMountable, Virtual Screen+Keyboard, FIFO 4-Key Eviction, NBT, StateAware
    // -------------------------------------------------------------------------

    @Test
    public void testSmartTerminalServerContractNodesFifoEvictionAndNbtPersistence() throws Exception {
        ItemSmartTerminalServer serverItem = new ItemSmartTerminalServer();
        DriverSmartTerminalServer driver = new DriverSmartTerminalServer(serverItem);
        ItemStack serverStack = new ItemStack(serverItem, 1, 0);

        assertTrue(driver.worksWith(serverStack));
        assertTrue(driver.worksWith(serverStack, Rack.class));
        assertFalse(driver.worksWith(serverStack, EnvironmentHost.class));
        assertEquals(Slot.RackMountable, driver.slot(serverStack));

        World serverWorld = createHeadlessWorld(false, 0, null);
        MockRackHolder rackHolder = new MockRackHolder(serverWorld, 10, 65, 20, new ItemStack[] { serverStack, null, null, null });
        ManagedEnvironment createdEnv = driver.createEnvironment(serverStack, rackHolder.rack);
        assertTrue(createdEnv instanceof SmartTerminalServer);
        assertNull(driver.createEnvironment(serverStack, null));

        final List<Node> connectedPeers = new ArrayList<Node>();
        final AtomicBoolean kbdRemoved = new AtomicBoolean(false);
        final String screenAddr = UUID.randomUUID()
            .toString();
        final String kbdAddr = UUID.randomUUID()
            .toString();

        Component mockScreenNode = createMockComponent(screenAddr, SmartTerminalServer.COMPONENT_NAME, null, connectedPeers, null);
        Component mockKbdNode = createMockComponent(kbdAddr, SmartTerminalServer.KEYBOARD_COMPONENT_NAME, null, null, kbdRemoved);
        SmartTerminalServer server = new SmartTerminalServer(rackHolder.rack, 0, mockScreenNode, mockKbdNode);
        rackHolder.mountables[0] = server;

        assertEquals(0, server.getConnectableCount());
        assertNull(server.getConnectableAt(0));
        assertSame(mockScreenNode, server.node());
        assertSame(mockKbdNode, server.getKeyboardNode());
        assertTrue(server.hasKeyboard());
        assertEquals(Collections.singletonList(kbdAddr), server.getAttachedKeyboardAddresses());
        assertNotNull(server.getDeviceInfo());
        assertEquals(0, server.getBoundCountInternal());

        // onConnect connects the virtual keyboard node automatically and registers server in manager.
        server.onConnect(mockScreenNode);
        assertTrue(connectedPeers.contains(mockKbdNode));
        assertSame(server, SmartTerminalManager.getServer(server.getServerUuid()));

        // onAnalyze returns both screen_t4 and keyboard nodes.
        Node[] analyzed = server.onAnalyze(null, 0, 0.5F, 0.5F, 0.5F);
        assertEquals(2, analyzed.length);
        assertSame(mockScreenNode, analyzed[0]);
        assertSame(mockKbdNode, analyzed[1]);

        // Idle StateAware must be empty until a terminal GUI is actively open.
        assertEquals(EnumSet.noneOf(StateAware.State.class), server.getCurrentState());

        // Bind 5 distinct Smart Terminals via Rack onActivate -> FIFO max 4, evicting the oldest!
        ItemSmartTerminal termItem = new ItemSmartTerminal();
        StubPlayerMP binder = createHeadlessPlayer(serverWorld, UUID.randomUUID(), "Binder", 10.5D, 65.0D, 21.5D);
        List<ItemStack> terminals = new ArrayList<ItemStack>();
        List<String> keys = new ArrayList<String>();
        for (int i = 0; i < 5; i++) {
            ItemStack st = new ItemStack(termItem, 1, 0);
            binder.heldItem = st;
            assertTrue(server.onActivate(binder, 0.5F, 0.5F));
            assertTrue(ItemSmartTerminal.isPaired(st));
            assertEquals(ItemSmartTerminal.BIND_MODE_RACK_SERVER, ItemSmartTerminal.getBindMode(st));
            assertEquals(server.getServerUuid(), ItemSmartTerminal.getTargetUuid(st));
            String k = ItemSmartTerminal.getBindingKey(st);
            assertFalse(k.isEmpty());
            terminals.add(st);
            keys.add(k);
        }

        assertEquals(SmartTerminalServer.MAX_BOUND_KEYS, server.getBoundCountInternal());
        assertFalse("Oldest key #0 must be evicted in FIFO order", server.isValidBindingKey(keys.get(0)));
        assertTrue(server.isValidBindingKey(keys.get(1)));
        assertTrue(server.isValidBindingKey(keys.get(2)));
        assertTrue(server.isValidBindingKey(keys.get(3)));
        assertTrue(server.isValidBindingKey(keys.get(4)));

        // Re-binding terminal #4 replaces its own key cleanly without evicting key #1!
        binder.heldItem = terminals.get(4);
        assertTrue(server.onActivate(binder, 0.5F, 0.5F));
        String renewedKey4 = ItemSmartTerminal.getBindingKey(terminals.get(4));
        assertFalse(renewedKey4.equals(keys.get(4)));
        assertEquals(4, server.getBoundCountInternal());
        assertTrue("Re-binding same terminal must NOT evict oldest other key", server.isValidBindingKey(keys.get(1)));
        assertTrue(server.isValidBindingKey(renewedKey4));

        // Callbacks: getRange / setRange clamping + getBoundCount + setResolution + setMode
        assertEquals(64.0D, ((Number) server.getRange(null, null)[0]).doubleValue(), 1e-6D);
        assertEquals(256.0D, ((Number) server.setRange(null, mockArgs(999.0D))[0]).doubleValue(), 1e-6D);
        assertEquals(8.0D, ((Number) server.setRange(null, mockArgs(1.0D))[0]).doubleValue(), 1e-6D);
        assertEquals(48.0D, ((Number) server.setRange(null, mockArgs(48.0D))[0]).doubleValue(), 1e-6D);
        assertEquals(4, ((Number) server.getBoundCount(null, null)[0]).intValue());
        assertEquals(Boolean.TRUE, server.setResolution(null, mockArgs(800, 600))[0]);
        assertEquals(Boolean.TRUE, server.setMode(null, mockArgs("pixel"))[0]);

        // NBT save/load persistence round-trip
        NBTTagCompound saved = new NBTTagCompound();
        server.save(saved);

        SmartTerminalServer restored = new SmartTerminalServer(rackHolder.rack, 0, null, null);
        restored.load(saved);
        assertEquals(server.getServerUuid(), restored.getServerUuid());
        assertEquals(48.0D, restored.getRange(), 1e-6D);
        assertEquals(4, restored.getBoundCountInternal());
        assertEquals(server.getBindingKeysSnapshot(), restored.getBindingKeysSnapshot());
        assertEquals(800, restored.getBuffer().getWidth());
        assertEquals(600, restored.getBuffer().getHeight());
        assertEquals(ScreenT4Buffer.MODE_PIXEL, restored.getBuffer().getDisplayMode());

        // Rack bus rewire: onDisconnect removes virtual keyboard node cleanly while keeping server
        // registered for immediate reconnection via onConnect.
        connectedPeers.clear();
        server.onDisconnect(mockScreenNode);
        assertTrue(kbdRemoved.get());
        assertFalse(server.isHostInvalidOrUnloaded());
        assertSame(server, SmartTerminalManager.getServer(server.getServerUuid()));

        kbdRemoved.set(false);
        server.onConnect(mockScreenNode);
        assertTrue(connectedPeers.contains(mockKbdNode));
        assertSame(server, SmartTerminalManager.getServer(server.getServerUuid()));

        // Rack unmount / chunk unload lifecycle Disposing/Disposed tears down server cleanly.
        server.onLifecycleStateChange(Lifecycle.LifecycleState.Disposed);
        assertTrue(kbdRemoved.get());
        assertTrue(server.isHostInvalidOrUnloaded());
        assertNull(SmartTerminalManager.getServer(server.getServerUuid()));
    }

    // -------------------------------------------------------------------------
    // 2. ItemSmartTerminal: Rack passthrough + Direct Physical T4 Binding + Forge Client-Eat Guard
    // -------------------------------------------------------------------------

    @Test
    public void testItemSmartTerminalRackAndPhysicalScreenT4BindingAndClientEatSafety() throws Exception {
        ItemSmartTerminal termItem = new ItemSmartTerminal();

        // 2a. Clicking an OC Rack: onItemUseFirst MUST return false on BOTH client & server
        World clientWorld = createHeadlessWorld(true, 0, null);
        World serverWorld = createHeadlessWorld(false, 0, null);
        StubRackTileEntity rackTe = createStubRackTileEntity(serverWorld);
        ((StubWorld) clientWorld).tileToReturn = rackTe;
        ((StubWorld) serverWorld).tileToReturn = rackTe;

        StubPlayerMP clientPlayer = createHeadlessPlayer(clientWorld, UUID.randomUUID(), "ClientP", 0, 64, 0);
        StubPlayerMP serverPlayer = createHeadlessPlayer(serverWorld, UUID.randomUUID(), "ServerP", 0, 64, 0);
        ItemStack stack = new ItemStack(termItem, 1, 0);

        assertFalse(termItem.onItemUseFirst(stack, clientPlayer, clientWorld, 5, 64, 5, 2, 0.5F, 0.5F, 0.5F));
        assertFalse(termItem.onItemUseFirst(stack, serverPlayer, serverWorld, 5, 64, 5, 2, 0.5F, 0.5F, 0.5F));
        assertTrue(termItem.doesSneakBypassUse(serverWorld, 5, 64, 5, serverPlayer));

        // 2b. Shift+Right-Click on physical TileEntityScreenT4:
        // CRITICAL: onItemUseFirst MUST return false on world.isRemote == true!
        TileEntityScreenT4 physScreen = new TileEntityScreenT4();
        physScreen.setWorldObj(serverWorld);
        physScreen.xCoord = 12;
        physScreen.yCoord = 70;
        physScreen.zCoord = -8;
        ((StubWorld) clientWorld).tileToReturn = physScreen;
        ((StubWorld) serverWorld).tileToReturn = physScreen;

        clientPlayer.sneaking = true;
        serverPlayer.sneaking = true;
        assertFalse(
            "Forge 1.7.10 client-eat guard: onItemUseFirst MUST return false on world.isRemote!",
            termItem.onItemUseFirst(stack, clientPlayer, clientWorld, 12, 70, -8, 2, 0.5F, 0.5F, 0.5F));
        assertFalse("Client click must NOT mutate ItemStack NBT locally", ItemSmartTerminal.isPaired(stack));
        assertTrue(
            "Client onItemUse returns true after onItemUseFirst to prevent air onItemRightClick",
            termItem.onItemUse(stack, clientPlayer, clientWorld, 12, 70, -8, 2, 0.5F, 0.5F, 0.5F));

        // Non-sneak click on T4 screen must NOT bind (lets BlockScreenT4 open normal GUI).
        serverPlayer.sneaking = false;
        assertFalse(termItem.onItemUseFirst(stack, serverPlayer, serverWorld, 12, 70, -8, 2, 0.5F, 0.5F, 0.5F));
        assertFalse(ItemSmartTerminal.isPaired(stack));

        // Server Shift+Right-Click binds cleanly to physical T4 Screen master origin!
        serverPlayer.sneaking = true;
        assertTrue(termItem.onItemUseFirst(stack, serverPlayer, serverWorld, 12, 70, -8, 2, 0.5F, 0.5F, 0.5F));
        assertTrue(ItemSmartTerminal.isPaired(stack));
        assertEquals(ItemSmartTerminal.BIND_MODE_PHYSICAL_T4, ItemSmartTerminal.getBindMode(stack));
        assertEquals(0, ItemSmartTerminal.getBoundDim(stack));
        assertEquals(12, ItemSmartTerminal.getBoundX(stack));
        assertEquals(70, ItemSmartTerminal.getBoundY(stack));
        assertEquals(-8, ItemSmartTerminal.getBoundZ(stack));
        assertNotNull(ItemSmartTerminal.getTargetUuid(stack));

        // Unpaired right-click in air sends unpaired chat error and opens no session.
        final List<ChatComponentTranslation> chats = new ArrayList<ChatComponentTranslation>();
        SmartTerminalManager.setTestChatSink(new SmartTerminalManager.TestChatSink() {

            @Override
            public void onChat(UUID playerUuid, ChatComponentTranslation msg) {
                chats.add(msg);
            }
        });
        ItemStack unpaired = new ItemStack(termItem, 1, 0);
        termItem.onItemRightClick(unpaired, serverWorld, serverPlayer);
        assertEquals(0, SmartTerminalManager.getActiveSessionCount());
        assertEquals(1, chats.size());
        assertEquals("chat.ocriscv.smart_terminal.unpaired", chats.get(0).getKey());
    }

    // -------------------------------------------------------------------------
    // 3. Wireless Range, Dimension, Key Eviction & Auto-Close on Tick (Rack + Physical T4)
    // -------------------------------------------------------------------------

    @Test
    public void testWirelessRangeDimensionAndKeyEvictionEnforcementOnOpenAndTick() throws Exception {
        World dim0 = createHeadlessWorld(false, 0, null);
        World dimNether = createHeadlessWorld(false, -1, null);

        MockRackHolder rackHolder = new MockRackHolder(dim0, 100, 64, 100, new ItemStack[4]);
        SmartTerminalServer server = new SmartTerminalServer(rackHolder.rack, 0, null, null);
        server.onLifecycleStateChange(Lifecycle.LifecycleState.Initialized);
        server.setRangeInternal(32.0D);

        ItemSmartTerminal termItem = new ItemSmartTerminal();
        ItemStack termStack = new ItemStack(termItem, 1, 0);

        UUID playerUuid = UUID.randomUUID();
        StubPlayerMP player = createHeadlessPlayer(dim0, playerUuid, "Alice", 110.0D, 64.0D, 100.0D);
        player.heldItem = termStack;
        assertTrue(server.onActivate(player, 0.5F, 0.5F));

        final List<PacketSmartTerminalOpen> openPackets = new ArrayList<PacketSmartTerminalOpen>();
        final List<PacketSmartTerminalFrame> framePackets = new ArrayList<PacketSmartTerminalFrame>();
        final List<ChatComponentTranslation> chats = new ArrayList<ChatComponentTranslation>();
        SmartTerminalManager.setTestPacketSink(new SmartTerminalManager.TestPacketSink() {

            @Override
            public void onOpenPacket(UUID uid, PacketSmartTerminalOpen pkt) {
                openPackets.add(pkt);
            }

            @Override
            public void onFramePacket(UUID uid, PacketSmartTerminalFrame pkt) {
                framePackets.add(pkt);
            }
        });
        SmartTerminalManager.setTestChatSink(new SmartTerminalManager.TestChatSink() {

            @Override
            public void onChat(UUID uid, ChatComponentTranslation msg) {
                chats.add(msg);
            }
        });

        // 3a. Player at 10 blocks (<= 32): open succeeds & server becomes State.IsWorking!
        assertTrue(SmartTerminalManager.tryOpenSession(player, termStack));
        assertEquals(1, SmartTerminalManager.getActiveSessionCount());
        assertEquals(EnumSet.of(StateAware.State.IsWorking), server.getCurrentState());
        assertEquals(1, openPackets.size());
        assertTrue(openPackets.get(0).isOpen());

        // Attach input listener to verify GUI_CLOSE is delivered when auto-closed on range exit.
        final AtomicInteger guiClosedCount = new AtomicInteger();
        server.setInputListener(new TileEntityScreenT4.GuiLifecycleInputListener() {

            @Override
            public void onGuiClosed(UUID pid) {
                guiClosedCount.incrementAndGet();
            }

            @Override
            public void onKeyEvent(int l, int k, char c, boolean p, int m) {}

            @Override
            public void onMouseMove(int x, int y, int w, int h, int b, int m) {}

            @Override
            public void onMouseButton(int b, boolean p, int x, int y, int w, int h, int m) {}

            @Override
            public void onMouseScroll(int d, int x, int y, int w, int h, int m) {}
        });

        // Still within 32 blocks on tick -> remains open!
        player.posX = 131.0D; // dist = 30.5 <= 32
        SmartTerminalManager.tickServer();
        assertEquals(1, SmartTerminalManager.getActiveSessionCount());

        // Walk beyond 32 blocks -> next server tick auto-closes GUI, releases inputs, sends notice!
        player.posX = 140.0D; // dist = 39.5 > 32
        SmartTerminalManager.tickServer();
        assertEquals(0, SmartTerminalManager.getActiveSessionCount());
        assertEquals(EnumSet.noneOf(StateAware.State.class), server.getCurrentState());
        assertEquals(1, guiClosedCount.get());
        assertEquals(2, openPackets.size());
        assertFalse(openPackets.get(1).isOpen());
        assertEquals("chat.ocriscv.smart_terminal.out_of_range", openPackets.get(1).getReasonKey());
        assertEquals("chat.ocriscv.smart_terminal.out_of_range", chats.get(chats.size() - 1).getKey());

        // Re-opening while still out of range -> rejected immediately!
        assertFalse(SmartTerminalManager.tryOpenSession(player, termStack));
        assertEquals(0, SmartTerminalManager.getActiveSessionCount());

        // Re-opening from another dimension (even at same X/Y/Z) -> rejected immediately!
        player.posX = 100.5D;
        player.worldObj = dimNether;
        player.dimension = -1;
        assertFalse(SmartTerminalManager.tryOpenSession(player, termStack));
        assertEquals(0, SmartTerminalManager.getActiveSessionCount());

        // Return to dim 0 within range -> open succeeds, then evict player's key via 4 new bindings!
        player.worldObj = dim0;
        player.dimension = 0;
        assertTrue(SmartTerminalManager.tryOpenSession(player, termStack));
        assertEquals(1, SmartTerminalManager.getActiveSessionCount());

        int openCountBeforeEvict = openPackets.size();
        for (int i = 0; i < SmartTerminalServer.MAX_BOUND_KEYS; i++) {
            player.heldItem = new ItemStack(termItem, 1, 0);
            server.onActivate(player, 0.5F, 0.5F);
        }
        assertEquals("Evicting active session's key must immediately close session", 0,
            SmartTerminalManager.getActiveSessionCount());
        assertTrue(openPackets.size() > openCountBeforeEvict);
        assertFalse(openPackets.get(openPackets.size() - 1).isOpen());

        // 3b. Physical TileEntityScreenT4 direct binding session & range enforcement
        OcRiscVConfig.smartTerminalRange = 24;
        TileEntityScreenT4 physScreen = new TileEntityScreenT4();
        physScreen.setWorldObj(dim0);
        physScreen.xCoord = 50;
        physScreen.yCoord = 64;
        physScreen.zCoord = 50;
        ((StubWorld) dim0).tileToReturn = physScreen;

        ItemStack physTerm = new ItemStack(termItem, 1, 0);
        player.posX = 55.0D;
        player.posY = 64.0D;
        player.posZ = 50.0D;
        player.sneaking = true;
        assertTrue(termItem.onItemUseFirst(physTerm, player, dim0, 50, 64, 50, 2, 0.5F, 0.5F, 0.5F));

        assertTrue(SmartTerminalManager.tryOpenSession(player, physTerm));
        assertEquals(1, SmartTerminalManager.getActiveSessionCount());
        assertTrue(
            "Physical T4 Screen must report remote network viewer while Smart Terminal session is open",
            physScreen.hasRemoteNetworkViewers());

        // Walk beyond configured 24-block range -> physical T4 session auto-closes on tick!
        player.posX = 90.0D;
        SmartTerminalManager.tickServer();
        assertEquals(0, SmartTerminalManager.getActiveSessionCount());
        assertFalse(physScreen.hasRemoteNetworkViewers());
    }

    // -------------------------------------------------------------------------
    // 4. RiscVArchitecture End-to-End Attachment to SmartTerminalServer + Streaming + Input Routing
    // -------------------------------------------------------------------------

    @Test
    public void testRiscVArchitectureAttachesToSmartTerminalServerEndToEnd() throws Exception {
        World serverWorld = createHeadlessWorld(false, 0, null);
        MockRackHolder rackHolder = new MockRackHolder(serverWorld, 0, 64, 0, new ItemStack[4]);

        String screenAddr = UUID.randomUUID()
            .toString();
        String kbdAddr = UUID.randomUUID()
            .toString();
        Component mockScreenNode = createMockComponent(screenAddr, SmartTerminalServer.COMPONENT_NAME, null, null, null);
        Component mockKbdNode = createMockComponent(kbdAddr, SmartTerminalServer.KEYBOARD_COMPONENT_NAME, null, null, null);
        SmartTerminalServer server = new SmartTerminalServer(rackHolder.rack, 0, mockScreenNode, mockKbdNode);
        server.onLifecycleStateChange(Lifecycle.LifecycleState.Initialized);
        server.getBuffer()
            .setResolution(320, 240);

        byte[] minimalKernel = buildMinimalRv64SpinKernel();
        SmartServerMachineEnv env = new SmartServerMachineEnv(server, screenAddr, kbdAddr, minimalKernel);
        RiscVArchitecture arch = new RiscVArchitecture(env.machine) {

            @Override
            protected int computeMemoryBytes(Iterable<ItemStack> components) {
                return 32 * 1024 * 1024;
            }
        };
        arch.recomputeMemory(Collections.<ItemStack>emptyList());
        assertTrue(arch.initialize());

        // Drive initial boot scan (synchronized call -> runThreaded)
        ExecutionResult res = arch.runThreaded(false);
        for (int step = 0; step < 6 && res instanceof ExecutionResult.SynchronizedCall; step++) {
            arch.runSynchronized();
            res = arch.runThreaded(true);
        }

        // Verify RiscVArchitecture attached to SmartTerminalServer identically to physical TileEntityScreenT4!
        assertSame(server, arch.getAttachedScreenT4Host());
        assertNull("Legacy TileEntityScreenT4 getter stays null when attached to SmartTerminalServer",
            arch.getAttachedScreenT4());
        assertTrue(
            "Virtual keyboard on SmartTerminalServer must make hasKeyboardComponent() return true",
            arch.hasKeyboardComponent());
        assertNotNull("InputListener must be bound on SmartTerminalServer", server.getInputListener());
        assertTrue(server.isClientVmActive());

        // Write into T4 framebuffer via console/text sync and verify pixel content + Stream V3 delivery!
        arch.syncT4DisplayOnServerThread();
        server.getBuffer()
            .fillRect(0, 0, 64, 64, 0x33AAFF);
        assertEquals(0x33AAFF, server.getBuffer().getPixel(10, 10));

        // Open a wireless Smart Terminal session and stream a complete keyframe via SmartTerminalManager!
        ItemSmartTerminal termItem = new ItemSmartTerminal();
        ItemStack termStack = new ItemStack(termItem, 1, 0);
        StubPlayerMP player = createHeadlessPlayer(serverWorld, UUID.randomUUID(), "SysAdmin", 4.0D, 64.0D, 4.0D);
        player.heldItem = termStack;
        assertTrue(server.onActivate(player, 0.5F, 0.5F));

        final List<PacketSmartTerminalOpen> opens = new ArrayList<PacketSmartTerminalOpen>();
        final List<PacketSmartTerminalFrame> frames = new ArrayList<PacketSmartTerminalFrame>();
        SmartTerminalManager.setTestPacketSink(new SmartTerminalManager.TestPacketSink() {

            @Override
            public void onOpenPacket(UUID uid, PacketSmartTerminalOpen pkt) {
                opens.add(pkt);
            }

            @Override
            public void onFramePacket(UUID uid, PacketSmartTerminalFrame pkt) {
                frames.add(pkt);
            }
        });

        assertTrue(SmartTerminalManager.tryOpenSession(player, termStack));
        assertEquals(1, opens.size());
        int sid = opens.get(0).getSessionId();

        // Pump ticks until off-thread ScreenT4ClientStream finishes encoding and delivers the keyframe
        long deadline = System.nanoTime() + 3_000_000_000L;
        while (frames.isEmpty() && System.nanoTime() < deadline) {
            SmartTerminalManager.tickServer();
            Thread.sleep(10L);
        }
        assertFalse("Expected Stream V3 frame chunk from SmartTerminalManager", frames.isEmpty());

        // Reassemble received chunks on client side and verify exact 24-bit TrueColor pixel!
        ScreenT4Buffer clientBuf = new ScreenT4Buffer(320, 240);
        ScreenT4StreamCodec.FrameReassembler reasm = new ScreenT4StreamCodec.FrameReassembler();
        try {
            ScreenT4StreamCodec.ReassemblyOutcome outcome = null;
            for (int i = 0; i < frames.size(); i++) {
                PacketSmartTerminalFrame f = frames.get(i);
                if (!f.isHeartbeatOnly()) {
                    outcome = reasm.onChunk(
                        clientBuf,
                        f.getStreamEpoch(),
                        f.getFrameSeq(),
                        f.getWidth(),
                        f.getHeight(),
                        f.getChunkIdx(),
                        f.getChunkCount(),
                        f.getFlags(),
                        f.getPayload(),
                        System.nanoTime());
                }
            }
            assertNotNull(outcome);
            assertEquals(ScreenT4StreamCodec.ReassemblyOutcome.ACTION_ACK_FRAME, outcome.action);
            assertEquals(0x33AAFF, clientBuf.getPixel(10, 10));
        } finally {
            reasm.close();
        }

        // Route keyboard, mouse, clipboard, mode switch, and Ctrl+Alt+Del via SmartTerminalManager!
        final AtomicInteger keyEvents = new AtomicInteger();
        final AtomicInteger mouseEvents = new AtomicInteger();
        final AtomicInteger clipEvents = new AtomicInteger();
        final AtomicInteger releaseEvents = new AtomicInteger();
        server.setInputListener(new TileEntityScreenT4.InputReleaseListener() {

            @Override
            public void onReleaseAllInputs(UUID pid) {
                releaseEvents.incrementAndGet();
            }

            @Override
            public void onKeyEvent(int l, int k, char c, boolean p, int m) {
                keyEvents.incrementAndGet();
            }

            @Override
            public void onMouseMove(int x, int y, int w, int h, int b, int m) {
                mouseEvents.incrementAndGet();
            }

            @Override
            public void onMouseButton(int b, boolean p, int x, int y, int w, int h, int m) {
                mouseEvents.incrementAndGet();
            }

            @Override
            public void onMouseScroll(int d, int x, int y, int w, int h, int m) {
                mouseEvents.incrementAndGet();
            }
        });
        SmartTerminalManager.handleInput(player, sid, PacketScreenT4Input.TYPE_KEY_DOWN, 30, 0, 'a', (byte) 0);
        SmartTerminalManager.handleInput(player, sid, PacketScreenT4Input.TYPE_MOUSE_DOWN, 20, 30, '\0', (byte) 0);
        SmartTerminalManager.handleControl(player, sid, PacketSmartTerminalControl.ACTION_CTRL_ALT_DEL, 0, 0);
        SmartTerminalManager.handleControl(player, sid, PacketSmartTerminalControl.ACTION_SET_MODE,
            ScreenT4Buffer.MODE_PIXEL, 0);

        assertEquals(7, keyEvents.get()); // 1 key_down + 6 key events from Ctrl+Alt+Del
        assertEquals(1, mouseEvents.get());
        assertEquals(1, releaseEvents.get());
        assertEquals(ScreenT4Buffer.MODE_PIXEL, server.getBuffer().getDisplayMode());

        // Clipboard listener verification
        server.setInputListener(new TileEntityScreenT4.ClipboardInputListener() {

            @Override
            public void onClipboard(String text, String playerName, boolean start, boolean end) {
                if ("hello\nworld".equals(text)) {
                    clipEvents.incrementAndGet();
                }
            }

            @Override
            public void onKeyEvent(int l, int k, char c, boolean p, int m) {}

            @Override
            public void onMouseMove(int x, int y, int w, int h, int b, int m) {}

            @Override
            public void onMouseButton(int b, boolean p, int x, int y, int w, int h, int m) {}

            @Override
            public void onMouseScroll(int d, int x, int y, int w, int h, int m) {}
        });
        SmartTerminalManager.handleClipboard(player, sid, "hello\nworld", true, true);
        assertEquals(1, clipEvents.get());

        // Close via control packet
        SmartTerminalManager.handleControl(player, sid, PacketSmartTerminalControl.ACTION_CLOSE, 0, 0);
        assertEquals(0, SmartTerminalManager.getActiveSessionCount());

        arch.close();
    }

    // -------------------------------------------------------------------------
    // 5. Packet Round-Trip Serialization (IDs 19..24), Zero ID Collisions & Dedicated-Server Safety
    // -------------------------------------------------------------------------

    @Test
    public void testPacketsRoundTripNoIdCollisionsConfigAndDedicatedServerBytecodeSafety() throws Exception {
        // 5a. Config range defaults & clamping (keeping CURRENT_CONFIG_VERSION == 6)
        assertEquals(6, OcRiscVConfig.CURRENT_CONFIG_VERSION);
        assertEquals(64, OcRiscVConfig.DEFAULT_SMART_TERMINAL_RANGE);
        OcRiscVConfig.smartTerminalRange = 2;
        assertEquals(8, OcRiscVConfig.getSmartTerminalRangeClamped());
        OcRiscVConfig.smartTerminalRange = 999;
        assertEquals(256, OcRiscVConfig.getSmartTerminalRangeClamped());
        OcRiscVConfig.smartTerminalRange = 96;
        assertEquals(96, OcRiscVConfig.getSmartTerminalRangeClamped());

        // 5b. Zero discriminator ID collisions across all mod packets 0..24
        int[] allPacketIds = new int[] { 0, 1, ScreenT4Packets.PACKET_ID_TILE, ScreenT4Packets.PACKET_ID_INPUT,
            ScreenT4Packets.PACKET_ID_SYNC_REQ, ScreenT4Packets.PACKET_ID_CONTROL,
            OcRiscVNetwork.PACKET_ID_DISC_MAKER_ACTION, OcRiscVNetwork.PACKET_ID_DISC_MAKER_SYNC,
            ScreenT4Packets.PACKET_ID_CLIPBOARD, ScreenT4Packets.PACKET_ID_STREAM_CHUNK,
            ScreenT4Packets.PACKET_ID_STREAM_ACK, OcRiscVNetwork.PACKET_ID_DATA_DOWNLOADER_ACTION,
            OcRiscVNetwork.PACKET_ID_DATA_DOWNLOADER_SYNC, PacketDataEraserAction.PACKET_ID,
            PacketDataEraserState.PACKET_ID, AudioPackets.PACKET_ID_STREAM, AudioPackets.PACKET_ID_MIC_UPLINK,
            AudioPackets.PACKET_ID_MIC_CONTROL, AudioPackets.PACKET_ID_CLIENT_STATE,
            SmartTerminalPackets.PACKET_ID_OPEN, SmartTerminalPackets.PACKET_ID_FRAME,
            SmartTerminalPackets.PACKET_ID_INPUT, SmartTerminalPackets.PACKET_ID_CONTROL,
            SmartTerminalPackets.PACKET_ID_CLIPBOARD, SmartTerminalPackets.PACKET_ID_ACK };
        Set<Integer> seenIds = new HashSet<Integer>();
        for (int id : allPacketIds) {
            assertTrue("Duplicate packet discriminator ID detected: " + id, seenIds.add(Integer.valueOf(id)));
        }
        assertEquals(19, SmartTerminalPackets.PACKET_ID_OPEN);
        assertEquals(20, SmartTerminalPackets.PACKET_ID_FRAME);
        assertEquals(21, SmartTerminalPackets.PACKET_ID_INPUT);
        assertEquals(22, SmartTerminalPackets.PACKET_ID_CONTROL);
        assertEquals(23, SmartTerminalPackets.PACKET_ID_CLIPBOARD);
        assertEquals(24, SmartTerminalPackets.PACKET_ID_ACK);

        // 5c. Packet 19: PacketSmartTerminalOpen round-trip (open + close + malformed rejection)
        UUID tid = UUID.randomUUID();
        PacketSmartTerminalOpen openOut = new PacketSmartTerminalOpen(
            42,
            tid,
            ItemSmartTerminal.BIND_MODE_RACK_SERVER,
            -1,
            10,
            72,
            -30,
            1280,
            960,
            ScreenT4Buffer.MODE_PIXEL,
            64,
            true,
            true,
            true,
            true,
            "Smart Terminal #1 (10, 72, -30)",
            "");
        PacketSmartTerminalOpen openIn = roundTrip(openOut, new PacketSmartTerminalOpen());
        assertTrue(openIn.isValid());
        assertEquals(42, openIn.getSessionId());
        assertEquals(tid, openIn.getTargetUuid());
        assertEquals(ItemSmartTerminal.BIND_MODE_RACK_SERVER, openIn.getBindMode());
        assertEquals(-1, openIn.getBoundDim());
        assertEquals(10, openIn.getBoundX());
        assertEquals(72, openIn.getBoundY());
        assertEquals(-30, openIn.getBoundZ());
        assertEquals(1280, openIn.getWidth());
        assertEquals(960, openIn.getHeight());
        assertEquals(ScreenT4Buffer.MODE_PIXEL, openIn.getDisplayMode());
        assertEquals(64, openIn.getMaxRange());
        assertTrue(openIn.isOpen());
        assertTrue(openIn.isLocalDirect());
        assertTrue(openIn.isVmActive());
        assertTrue(openIn.isPixelModeActive());
        assertEquals("Smart Terminal #1 (10, 72, -30)", openIn.getTitle());

        PacketSmartTerminalOpen closeIn = roundTrip(
            PacketSmartTerminalOpen.close(42, tid, "chat.ocriscv.smart_terminal.out_of_range"),
            new PacketSmartTerminalOpen());
        assertTrue(closeIn.isValid());
        assertFalse(closeIn.isOpen());
        assertEquals("chat.ocriscv.smart_terminal.out_of_range", closeIn.getReasonKey());

        // 5d. Packet 20: PacketSmartTerminalFrame round-trip (data chunk + local-direct heartbeat + anti-DoS)
        byte[] samplePayload = new byte[] { 1, 2, 3, 4, 5, 6, 7, 8 };
        byte hostFlags = PacketSmartTerminalFrame
            .packHostStateFlags(false, true, true, false, ScreenT4Buffer.MODE_PIXEL);
        PacketSmartTerminalFrame frameOut = new PacketSmartTerminalFrame(
            42,
            3,
            17,
            1280,
            720,
            0,
            2,
            (byte) (PacketScreenT4StreamChunk.FLAG_KEYFRAME | PacketScreenT4StreamChunk.FLAG_CODEC_H264),
            hostFlags,
            samplePayload);
        PacketSmartTerminalFrame frameIn = roundTrip(frameOut, new PacketSmartTerminalFrame());
        assertTrue(frameIn.isValid());
        assertEquals(42, frameIn.getSessionId());
        assertEquals(3, frameIn.getStreamEpoch());
        assertEquals(17, frameIn.getFrameSeq());
        assertEquals(1280, frameIn.getWidth());
        assertEquals(720, frameIn.getHeight());
        assertEquals(0, frameIn.getChunkIdx());
        assertEquals(2, frameIn.getChunkCount());
        assertTrue(frameIn.isVmActive());
        assertTrue(frameIn.isPixelModeActive());
        assertFalse(frameIn.isHeartbeatOnly());
        assertEquals(ScreenT4Buffer.MODE_PIXEL, frameIn.getDisplayMode());
        assertArrayEquals(samplePayload, frameIn.getPayload());

        PacketSmartTerminalFrame hbIn = roundTrip(
            PacketSmartTerminalFrame.heartbeat(42, 1280, 960, true, true, false, ScreenT4Buffer.MODE_TEXT),
            new PacketSmartTerminalFrame());
        assertTrue(hbIn.isValid());
        assertTrue(hbIn.isHeartbeatOnly());
        assertTrue(hbIn.isLocalDirectActive());
        assertEquals(ScreenT4Buffer.MODE_TEXT, hbIn.getDisplayMode());
        assertEquals(0, hbIn.getPayload().length);

        // Oversized payload anti-DoS rejection in PacketSmartTerminalFrame
        ByteBuf badFrame = Unpooled.buffer();
        badFrame.writeInt(42);
        badFrame.writeInt(1);
        badFrame.writeInt(1);
        badFrame.writeShort(1280);
        badFrame.writeShort(720);
        badFrame.writeShort(0);
        badFrame.writeShort(1);
        badFrame.writeByte(0);
        badFrame.writeByte(0);
        badFrame.writeInt(ScreenT4StreamCodec.MAX_CHUNK_PAYLOAD_BYTES + 1024);
        PacketSmartTerminalFrame badFrameIn = new PacketSmartTerminalFrame();
        badFrameIn.fromBytes(badFrame);
        assertFalse(badFrameIn.isValid());

        // 5e. Packet 21: PacketSmartTerminalInput round-trip
        PacketSmartTerminalInput inpIn = roundTrip(
            PacketSmartTerminalInput.keyEvent(42, true, 30, 'A', PacketScreenT4Input.MOD_SHIFT),
            new PacketSmartTerminalInput());
        assertTrue(inpIn.isValid());
        assertEquals(42, inpIn.getSessionId());
        assertEquals(PacketScreenT4Input.TYPE_KEY_DOWN, inpIn.getEventType());
        assertEquals(30, inpIn.getArg0());
        assertEquals('A', inpIn.getTypedChar());
        assertEquals(PacketScreenT4Input.MOD_SHIFT, inpIn.getModifiers() & 0xFF);

        // 5f. Packet 22: PacketSmartTerminalControl round-trip
        PacketSmartTerminalControl ctrlIn = roundTrip(
            PacketSmartTerminalControl.setResolution(42, 1024, 768),
            new PacketSmartTerminalControl());
        assertTrue(ctrlIn.isValid());
        assertEquals(42, ctrlIn.getSessionId());
        assertEquals(PacketSmartTerminalControl.ACTION_SET_RESOLUTION, ctrlIn.getAction());
        assertEquals(1024, ctrlIn.getArg0());
        assertEquals(768, ctrlIn.getArg1());

        // 5g. Packet 23: PacketSmartTerminalClipboard round-trip + anti-DoS cap
        PacketSmartTerminalClipboard clipIn = roundTrip(
            new PacketSmartTerminalClipboard(42, "UTF-8 测试 text", true, true),
            new PacketSmartTerminalClipboard());
        assertTrue(clipIn.isValid());
        assertEquals(42, clipIn.getSessionId());
        assertTrue(clipIn.isStart());
        assertTrue(clipIn.isEnd());
        assertEquals("UTF-8 测试 text", clipIn.getText());

        ByteBuf badClip = Unpooled.buffer();
        badClip.writeInt(42);
        badClip.writeByte(PacketScreenT4Clipboard.FLAG_START);
        badClip.writeInt(PacketScreenT4Clipboard.MAX_CHUNK_UTF8_BYTES + 100);
        PacketSmartTerminalClipboard badClipIn = new PacketSmartTerminalClipboard();
        badClipIn.fromBytes(badClip);
        assertFalse(badClipIn.isValid());

        // 5h. Packet 24: PacketSmartTerminalAck round-trip
        PacketSmartTerminalAck ackIn = roundTrip(
            new PacketSmartTerminalAck(
                42,
                5,
                99,
                (byte) (PacketScreenT4StreamAck.FLAG_STREAM_V3 | PacketScreenT4StreamAck.FLAG_CODEC_H264),
                512 * 1024),
            new PacketSmartTerminalAck());
        assertTrue(ackIn.isValid());
        assertEquals(42, ackIn.getSessionId());
        assertEquals(5, ackIn.getStreamEpoch());
        assertEquals(99, ackIn.getLastAppliedSeq());
        assertTrue(ackIn.supportsH264());
        assertEquals(512 * 1024, ackIn.getRecvWindowBytes());

        // 5i. Dedicated-server bytecode safety scan: ZERO org/lwjgl/, ZERO client GUI leaks!
        Class<?>[] strictServerClasses = new Class<?>[] { IScreenT4Host.class, CommonProxy.class,
            SmartTerminalServer.class, SmartTerminalServer.VirtualKeyboardEnvironment.class,
            ItemSmartTerminalServer.class, DriverSmartTerminalServer.class, SmartTerminalManager.class,
            SmartTerminalManager.ActiveSession.class, SmartTerminalPackets.class, PacketSmartTerminalOpen.class,
            PacketSmartTerminalOpen.Handler.class, PacketSmartTerminalFrame.class,
            PacketSmartTerminalFrame.Handler.class, PacketSmartTerminalInput.class,
            PacketSmartTerminalInput.Handler.class, PacketSmartTerminalControl.class,
            PacketSmartTerminalControl.Handler.class, PacketSmartTerminalClipboard.class,
            PacketSmartTerminalClipboard.Handler.class, PacketSmartTerminalAck.class,
            PacketSmartTerminalAck.Handler.class };
        for (int i = 0; i < strictServerClasses.length; i++) {
            String cpAscii = readClassBytesAscii(strictServerClasses[i]);
            assertFalse(strictServerClasses[i].getName() + " MUST NOT reference org/lwjgl/",
                cpAscii.contains("org/lwjgl/"));
            assertFalse(strictServerClasses[i].getName() + " MUST NOT reference net/minecraft/client/",
                cpAscii.contains("net/minecraft/client/"));
            assertFalse(strictServerClasses[i].getName() + " MUST NOT reference com/ocriscv/terminal/client/",
                cpAscii.contains("com/ocriscv/terminal/client/"));
        }

        // ItemSmartTerminal has @SideOnly(Side.CLIENT) registerIcons(IIconRegister), but MUST NOT
        // reference org/lwjgl/ or com/ocriscv/terminal/client/ anywhere!
        String itemTermAscii = readClassBytesAscii(ItemSmartTerminal.class);
        assertFalse("ItemSmartTerminal MUST NOT reference org/lwjgl/", itemTermAscii.contains("org/lwjgl/"));
        assertFalse("ItemSmartTerminal MUST NOT reference com/ocriscv/terminal/client/",
            itemTermAscii.contains("com/ocriscv/terminal/client/"));
    }

    // -------------------------------------------------------------------------
    // Headless Test Fixtures & Helpers
    // -------------------------------------------------------------------------

    private static <T extends cpw.mods.fml.common.network.simpleimpl.IMessage> T roundTrip(T src, T dst) {
        ByteBuf buf = Unpooled.buffer();
        src.toBytes(buf);
        dst.fromBytes(buf);
        return dst;
    }

    private static String readClassBytesAscii(Class<?> cls) throws Exception {
        String resPath = cls.getName()
            .replace('.', '/') + ".class";
        InputStream in = cls.getClassLoader()
            .getResourceAsStream(resPath);
        assertNotNull("Missing class resource: " + resPath, in);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n > 0) {
                    out.write(buf, 0, n);
                }
            }
            return new String(out.toByteArray(), StandardCharsets.ISO_8859_1);
        } finally {
            in.close();
        }
    }

    private static Arguments mockArgs(final Object... values) {
        return (Arguments) Proxy
            .newProxyInstance(Arguments.class.getClassLoader(), new Class<?>[] { Arguments.class }, new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    String name = method.getName();
                    if ("count".equals(name)) {
                        return Integer.valueOf(values.length);
                    }
                    int idx = (args != null && args.length > 0 && args[0] instanceof Integer)
                        ? ((Integer) args[0]).intValue()
                        : 0;
                    Object v = (idx >= 0 && idx < values.length) ? values[idx] : null;
                    if ("checkInteger".equals(name)) {
                        return Integer.valueOf(((Number) v).intValue());
                    }
                    if ("checkDouble".equals(name)) {
                        return Double.valueOf(((Number) v).doubleValue());
                    }
                    if ("checkString".equals(name)) {
                        return String.valueOf(v);
                    }
                    if ("checkBoolean".equals(name)) {
                        return Boolean.valueOf(Boolean.TRUE.equals(v));
                    }
                    return defaultReturn(method.getReturnType());
                }
            });
    }

    private static Component createMockComponent(final String address, final String compName, final Object host,
        final List<Node> connectedOut, final AtomicBoolean removedFlag) {
        return (Component) Proxy.newProxyInstance(
            Component.class.getClassLoader(),
            new Class<?>[] { Component.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    String m = method.getName();
                    if ("equals".equals(m) && args != null && args.length == 1) {
                        return Boolean.valueOf(proxy == args[0]);
                    }
                    if ("hashCode".equals(m)) {
                        return Integer.valueOf(System.identityHashCode(proxy));
                    }
                    if ("toString".equals(m)) {
                        return "MockComponent(" + compName + "@" + address + ")";
                    }
                    if ("address".equals(m)) {
                        return address;
                    }
                    if ("name".equals(m)) {
                        return compName;
                    }
                    if ("host".equals(m)) {
                        return host;
                    }
                    if ("connect".equals(m) && args != null && args.length == 1 && args[0] instanceof Node) {
                        if (connectedOut != null) {
                            connectedOut.add((Node) args[0]);
                        }
                        return null;
                    }
                    if ("remove".equals(m)) {
                        if (removedFlag != null) {
                            removedFlag.set(true);
                        }
                        return null;
                    }
                    if ("canBeReachedFrom".equals(m) || "canBeSeenFrom".equals(m)) {
                        return Boolean.TRUE;
                    }
                    return defaultReturn(method.getReturnType());
                }
            });
    }

    private static final class MockRackHolder {

        final World world;
        final double x;
        final double y;
        final double z;
        final ItemStack[] stacks;
        final SmartTerminalServer[] mountables = new SmartTerminalServer[4];
        final Rack rack;

        MockRackHolder(World world, double x, double y, double z, ItemStack[] stacks) {
            this.world = world;
            this.x = x;
            this.y = y;
            this.z = z;
            this.stacks = Arrays.copyOf(stacks, 4);
            this.rack = (Rack) Proxy
                .newProxyInstance(Rack.class.getClassLoader(), new Class<?>[] { Rack.class }, new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String m = method.getName();
                        if ("equals".equals(m) && args != null && args.length == 1) {
                            return Boolean.valueOf(proxy == args[0]);
                        }
                        if ("hashCode".equals(m)) {
                            return Integer.valueOf(System.identityHashCode(proxy));
                        }
                        if ("toString".equals(m)) {
                            return "MockRack(" + MockRackHolder.this.x + "," + MockRackHolder.this.y + ","
                                + MockRackHolder.this.z + ")";
                        }
                        if ("world".equals(m)) {
                            return MockRackHolder.this.world;
                        }
                        if ("xPosition".equals(m)) {
                            return Double.valueOf(MockRackHolder.this.x + 0.5D);
                        }
                        if ("yPosition".equals(m)) {
                            return Double.valueOf(MockRackHolder.this.y + 0.5D);
                        }
                        if ("zPosition".equals(m)) {
                            return Double.valueOf(MockRackHolder.this.z + 0.5D);
                        }
                        if ("getSizeInventory".equals(m)) {
                            return Integer.valueOf(MockRackHolder.this.stacks.length);
                        }
                        if ("getStackInSlot".equals(m) && args != null && args.length == 1) {
                            int idx = ((Integer) args[0]).intValue();
                            return (idx >= 0 && idx < MockRackHolder.this.stacks.length)
                                ? MockRackHolder.this.stacks[idx]
                                : null;
                        }
                        if ("getMountable".equals(m) && args != null && args.length == 1) {
                            int idx = ((Integer) args[0]).intValue();
                            return (idx >= 0 && idx < mountables.length) ? mountables[idx] : null;
                        }
                        if ("indexOfMountable".equals(m) && args != null && args.length == 1) {
                            for (int i = 0; i < mountables.length; i++) {
                                if (mountables[i] == args[0]) {
                                    return Integer.valueOf(i);
                                }
                            }
                            return Integer.valueOf(-1);
                        }
                        return defaultReturn(method.getReturnType());
                    }
                });
        }
    }

    private static final class SmartServerMachineEnv {

        final Map<String, String> components = new LinkedHashMap<String, String>();
        final Map<String, Component> byAddr = new HashMap<String, Component>();
        final Deque<Signal> signals = new ArrayDeque<Signal>();
        final Machine machine;

        SmartServerMachineEnv(final SmartTerminalServer server, final String screenAddr, final String kbdAddr,
            final byte[] kernelImage) {
            final String eepromAddr = "eeprom-st-test";
            final String fsAddr = "fs-st-test";
            final String gpuAddr = "gpu-st-test";

            components.put(eepromAddr, "eeprom");
            components.put(fsAddr, "filesystem");
            components.put(gpuAddr, GraphicsAcceleratorEnvironment.COMPONENT_NAME);
            components.put(screenAddr, SmartTerminalServer.COMPONENT_NAME);
            components.put(kbdAddr, SmartTerminalServer.KEYBOARD_COMPONENT_NAME);

            GraphicsAcceleratorEnvironment gfxEnv = new GraphicsAcceleratorEnvironment(null);
            byAddr.put(
                gpuAddr,
                createMockComponent(gpuAddr, GraphicsAcceleratorEnvironment.COMPONENT_NAME, gfxEnv, null, null));
            byAddr.put(screenAddr, createMockComponent(screenAddr, SmartTerminalServer.COMPONENT_NAME, server, null, null));
            byAddr.put(
                kbdAddr,
                createMockComponent(
                    kbdAddr,
                    SmartTerminalServer.KEYBOARD_COMPONENT_NAME,
                    server.getKeyboardEnvironment(),
                    null,
                    null));

            final Network mockNetwork = (Network) Proxy.newProxyInstance(
                Network.class.getClassLoader(),
                new Class<?>[] { Network.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("node".equals(method.getName()) && args != null && args.length == 1) {
                            return byAddr.get(args[0]);
                        }
                        return defaultReturn(method.getReturnType());
                    }
                });

            final Node machineNode = (Node) Proxy
                .newProxyInstance(Node.class.getClassLoader(), new Class<?>[] { Node.class }, new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("network".equals(method.getName())) {
                            return mockNetwork;
                        }
                        if ("address".equals(method.getName())) {
                            return "machine-st-test";
                        }
                        return defaultReturn(method.getReturnType());
                    }
                });

            final MachineHost mockHost = (MachineHost) Proxy.newProxyInstance(
                MachineHost.class.getClassLoader(),
                new Class<?>[] { MachineHost.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("internalComponents".equals(method.getName())) {
                            return Collections.<ItemStack>emptyList();
                        }
                        return defaultReturn(method.getReturnType());
                    }
                });

            final int[] fsCursor = new int[1];
            this.machine = (Machine) Proxy.newProxyInstance(
                Machine.class.getClassLoader(),
                new Class<?>[] { Machine.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String name = method.getName();
                        if ("host".equals(name)) {
                            return mockHost;
                        }
                        if ("node".equals(name)) {
                            return machineNode;
                        }
                        if ("components".equals(name)) {
                            return components;
                        }
                        if ("isRunning".equals(name)) {
                            return Boolean.TRUE;
                        }
                        if ("isPaused".equals(name)) {
                            return Boolean.FALSE;
                        }
                        if ("worldTime".equals(name)) {
                            return Long.valueOf(100L);
                        }
                        if ("popSignal".equals(name)) {
                            return signals.pollFirst();
                        }
                        if ("invoke".equals(name) && args != null && args.length >= 2) {
                            String addr = String.valueOf(args[0]);
                            String fn = String.valueOf(args[1]);
                            Object[] fnArgs = (args.length >= 3 && args[2] instanceof Object[]) ? (Object[]) args[2]
                                : new Object[0];
                            if (eepromAddr.equals(addr) && "get".equals(fn)) {
                                return new Object[] { "OCLINUX1".getBytes(StandardCharsets.US_ASCII) };
                            }
                            if (fsAddr.equals(addr)) {
                                if ("exists".equals(fn)) {
                                    String p = fnArgs.length > 0 ? String.valueOf(fnArgs[0]) : "";
                                    return new Object[] { Boolean.valueOf("/boot/Image".equals(p)) };
                                }
                                if ("isDirectory".equals(fn)) {
                                    return new Object[] { Boolean.FALSE };
                                }
                                if ("size".equals(fn)) {
                                    return new Object[] { Long.valueOf(kernelImage.length) };
                                }
                                if ("open".equals(fn)) {
                                    fsCursor[0] = 0;
                                    return new Object[] { Integer.valueOf(1) };
                                }
                                if ("read".equals(fn)) {
                                    int rem = kernelImage.length - fsCursor[0];
                                    if (rem <= 0) {
                                        return new Object[] { null };
                                    }
                                    int req = (fnArgs.length >= 2 && fnArgs[1] instanceof Number)
                                        ? ((Number) fnArgs[1]).intValue()
                                        : rem;
                                    int take = Math.min(rem, Math.max(1, req));
                                    byte[] chunk = Arrays.copyOfRange(kernelImage, fsCursor[0], fsCursor[0] + take);
                                    fsCursor[0] += take;
                                    return new Object[] { chunk };
                                }
                                if ("close".equals(fn)) {
                                    return new Object[] { Boolean.TRUE };
                                }
                            }
                        }
                        return defaultReturn(method.getReturnType());
                    }
                });
        }
    }

    /** Minimal valid RISC-V Linux Image header + WFI idle loop so RiscVArchitecture boots cleanly in tests. */
    private static byte[] buildMinimalRv64SpinKernel() {
        byte[] img = new byte[4096];
        // RISC-V Linux Image magic "RISCV\0\0\0" at offset 48, image_size at 16, text_offset at 8
        img[0] = 0x73; // wfi (0x10500073)
        img[1] = 0x00;
        img[2] = 0x50;
        img[3] = 0x10;
        img[4] = 0x6F; // jal x0, -4 (0xFFDFF06F)
        img[5] = (byte) 0xF0;
        img[6] = (byte) 0xDF;
        img[7] = (byte) 0xFF;
        // text_offset = 0x200000 (little endian u64 at 8)
        img[10] = 0x20;
        // image_size = 4096 (little endian u64 at 16)
        img[17] = 0x10;
        // magic "RISCV\0\0\0" at 48
        img[48] = 'R';
        img[49] = 'I';
        img[50] = 'S';
        img[51] = 'C';
        img[52] = 'V';
        return img;
    }

    private static final class StubWorld extends World {

        TileEntity tileToReturn;

        StubWorld() {
            super(null, null, (WorldProvider) null, (WorldSettings) null, null);
        }

        @Override
        public boolean blockExists(int x, int y, int z) {
            return tileToReturn != null;
        }

        @Override
        public TileEntity getTileEntity(int x, int y, int z) {
            return tileToReturn;
        }

        @Override
        public int getBlockMetadata(int x, int y, int z) {
            return 0;
        }

        @Override
        public void playSoundAtEntity(Entity entity, String sound, float vol, float pitch) {}

        @Override
        protected IChunkProvider createChunkProvider() {
            return null;
        }

        @Override
        protected int func_152379_p() {
            return 0;
        }

        @Override
        public Entity getEntityByID(int id) {
            return null;
        }
    }

    private static class StubPlayerMP extends EntityPlayerMP {

        UUID stubUuid;
        String stubName;
        boolean sneaking;
        ItemStack heldItem;
        final List<IChatComponent> chatOut = new ArrayList<IChatComponent>();

        StubPlayerMP() {
            super(null, null, null, null);
        }

        @Override
        public UUID getUniqueID() {
            return stubUuid;
        }

        @Override
        public String getCommandSenderName() {
            return stubName;
        }

        @Override
        public boolean isSneaking() {
            return sneaking;
        }

        @Override
        public ItemStack getHeldItem() {
            return heldItem;
        }

        @Override
        public void addChatMessage(IChatComponent component) {
            if (component != null) {
                chatOut.add(component);
            }
        }
    }

    private static final class StubRackTileEntity extends TileEntity implements Rack {

        @Override
        public int indexOfMountable(RackMountable mountable) {
            return -1;
        }

        @Override
        public RackMountable getMountable(int slot) {
            return null;
        }

        @Override
        public NBTTagCompound getMountableData(int slot) {
            return null;
        }

        @Override
        public void markChanged(int slot) {}

        @Override
        public Node sidedNode(ForgeDirection side) {
            return null;
        }

        @Override
        public boolean canConnect(ForgeDirection side) {
            return false;
        }

        @Override
        public World world() {
            return worldObj;
        }

        @Override
        public double xPosition() {
            return xCoord + 0.5;
        }

        @Override
        public double yPosition() {
            return yCoord + 0.5;
        }

        @Override
        public double zPosition() {
            return zCoord + 0.5;
        }

        @Override
        public void markChanged() {}

        @Override
        public ForgeDirection facing() {
            return ForgeDirection.NORTH;
        }

        @Override
        public ForgeDirection toGlobal(ForgeDirection value) {
            return value;
        }

        @Override
        public ForgeDirection toLocal(ForgeDirection value) {
            return value;
        }

        @Override
        public int getSizeInventory() {
            return 4;
        }

        @Override
        public ItemStack getStackInSlot(int slotIn) {
            return null;
        }

        @Override
        public ItemStack decrStackSize(int index, int count) {
            return null;
        }

        @Override
        public ItemStack getStackInSlotOnClosing(int index) {
            return null;
        }

        @Override
        public void setInventorySlotContents(int index, ItemStack stack) {}

        @Override
        public String getInventoryName() {
            return "stub_rack";
        }

        @Override
        public boolean hasCustomInventoryName() {
            return false;
        }

        @Override
        public int getInventoryStackLimit() {
            return 1;
        }

        @Override
        public boolean isUseableByPlayer(EntityPlayer player) {
            return true;
        }

        @Override
        public void openInventory() {}

        @Override
        public void closeInventory() {}

        @Override
        public boolean isItemValidForSlot(int index, ItemStack stack) {
            return false;
        }
    }

    private static StubRackTileEntity createStubRackTileEntity(World world) throws Exception {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field theUnsafe = unsafeClass.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        Object unsafe = theUnsafe.get(null);
        StubRackTileEntity te = (StubRackTileEntity) unsafeClass.getMethod("allocateInstance", Class.class)
            .invoke(unsafe, StubRackTileEntity.class);
        te.setWorldObj(world);
        return te;
    }

    private static World createHeadlessWorld(boolean isRemote, int dimId, TileEntity tile) throws Exception {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field theUnsafe = unsafeClass.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        Object unsafe = theUnsafe.get(null);
        StubWorld world = (StubWorld) unsafeClass.getMethod("allocateInstance", Class.class)
            .invoke(unsafe, StubWorld.class);
        world.isRemote = isRemote;
        world.tileToReturn = tile;
        WorldProvider provider = new WorldProvider() {

            @Override
            public String getDimensionName() {
                return "SmartTerminalTestDim";
            }
        };
        provider.dimensionId = dimId;
        Field providerField = World.class.getField("provider");
        long offset = ((Long) unsafeClass.getMethod("objectFieldOffset", Field.class)
            .invoke(unsafe, providerField)).longValue();
        unsafeClass.getMethod("putObject", Object.class, long.class, Object.class)
            .invoke(unsafe, world, Long.valueOf(offset), provider);
        return world;
    }

    private static StubPlayerMP createHeadlessPlayer(World world, UUID uuid, String name, double px, double py,
        double pz) throws Exception {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field theUnsafe = unsafeClass.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        Object unsafe = theUnsafe.get(null);
        StubPlayerMP player = (StubPlayerMP) unsafeClass.getMethod("allocateInstance", Class.class)
            .invoke(unsafe, StubPlayerMP.class);
        player.worldObj = world;
        player.stubUuid = uuid;
        player.stubName = name;
        player.posX = px;
        player.posY = py;
        player.posZ = pz;
        player.dimension = (world != null && world.provider != null) ? world.provider.dimensionId : 0;
        return player;
    }

    private static Object defaultReturn(Class<?> type) {
        if (type == boolean.class) {
            return Boolean.FALSE;
        }
        if (type == int.class) {
            return Integer.valueOf(0);
        }
        if (type == long.class) {
            return Long.valueOf(0L);
        }
        if (type == double.class) {
            return Double.valueOf(0.0D);
        }
        if (type == float.class) {
            return Float.valueOf(0.0F);
        }
        if (type == short.class) {
            return Short.valueOf((short) 0);
        }
        if (type == byte.class) {
            return Byte.valueOf((byte) 0);
        }
        if (type == char.class) {
            return Character.valueOf('\0');
        }
        return null;
    }
}
