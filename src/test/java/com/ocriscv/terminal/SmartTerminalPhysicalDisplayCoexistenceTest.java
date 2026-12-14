package com.ocriscv.terminal;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.World;
import net.minecraft.world.WorldProvider;
import net.minecraft.world.WorldSettings;
import net.minecraft.world.chunk.IChunkProvider;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.display.GraphicsAcceleratorEnvironment;
import com.ocriscv.display.IScreenT4Host;
import com.ocriscv.display.PacketScreenT4Input;
import com.ocriscv.display.ScreenT4Buffer;
import com.ocriscv.display.ScreenT4DirectSwapchain;
import com.ocriscv.display.ScreenT4LocalBridge;
import com.ocriscv.display.TileEntityScreenT4;
import com.ocriscv.oc.OcConsoleBridge;
import com.ocriscv.oc.RiscVArchitecture;
import com.ocriscv.platform.FramebufferDevice;
import com.ocriscv.platform.GfxAccelDevice;
import com.ocriscv.platform.VirtioGpuDevice;

import li.cil.oc.api.component.RackBusConnectable;
import li.cil.oc.api.component.RackMountable;
import li.cil.oc.api.internal.Rack;
import li.cil.oc.api.machine.ExecutionResult;
import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.machine.MachineHost;
import li.cil.oc.api.machine.Signal;
import li.cil.oc.api.network.Component;
import li.cil.oc.api.network.Environment;
import li.cil.oc.api.network.Message;
import li.cil.oc.api.network.Network;
import li.cil.oc.api.network.Node;
import li.cil.oc.api.util.Lifecycle;
import li.cil.oc.api.util.StateAware;

/**
 * Headless dedicated-server-safe unit &amp; integration tests verifying Bug 1 of v0.23.2:
 * <ul>
 * <li>Physical {@link TileEntityScreenT4} + {@link SmartTerminalServer} co-existence in both UUID
 * orders with physical-first sticky primary selection and mirrored fan-out across text,
 * {@link FramebufferDevice}, {@link VirtioGpuDevice}, {@link GfxAccelDevice}, input, and Turbo
 * streaming.</li>
 * <li>Hot-plug, hot-unplug, promotion/demotion without blanking, multi-VM ownership isolation, and
 * headless Rack ({@link SmartTerminalServer}-only) compatibility.</li>
 * <li>Multi-consumer-safe {@link ScreenT4DirectSwapchain} sequence tracking (zero frame/dirty-band
 * stealing and automatic full-frame catch-up after culling).</li>
 * <li>{@link OcConsoleBridge} multi-host per-buffer fast-scroll &amp; dirty preservation.</li>
 * <li>Classic OC Tier 1–3 physical {@code "screen"} preference over Rack {@code TerminalServer}
 * and co-existence with {@link SmartTerminalServer}.</li>
 * </ul>
 */
public class SmartTerminalPhysicalDisplayCoexistenceTest {

    private boolean savedForceNetworkCodec;

    @Before
    public void setUp() {
        savedForceNetworkCodec = OcRiscVConfig.screenT4ForceNetworkCodecInSingleplayer;
        OcRiscVConfig.screenT4ForceNetworkCodecInSingleplayer = false;
        SmartTerminalManager.clearAll();
        SmartTerminalManager.setIntegratedSingleplayerOverrideForTest(Boolean.FALSE);
        ScreenT4LocalBridge.clearAll();
    }

    @After
    public void tearDown() {
        SmartTerminalManager.clearAll();
        SmartTerminalManager.setIntegratedSingleplayerOverrideForTest(null);
        ScreenT4LocalBridge.clearAll();
        OcRiscVConfig.screenT4ForceNetworkCodecInSingleplayer = savedForceNetworkCodec;
    }

    // -------------------------------------------------------------------------
    // 1. Physical T4 + SmartTerminalServer Co-Existence (Both UUID Orders)
    // -------------------------------------------------------------------------

    @Test
    public void testPhysicalT4AndSmartTerminalServerCoexistenceBothUuidOrders() throws Exception {
        // Order A: SmartTerminalServer UUID sorts strictly BEFORE physical TileEntityScreenT4 UUID.
        verifyCoexistenceForUuidOrder(
            "ffffffff-0000-0000-0000-000000000002",
            "00000000-0000-0000-0000-000000000001");

        // Order B: Physical TileEntityScreenT4 UUID sorts strictly BEFORE SmartTerminalServer UUID.
        verifyCoexistenceForUuidOrder(
            "00000000-0000-0000-0000-000000000001",
            "ffffffff-0000-0000-0000-000000000002");
    }

    private void verifyCoexistenceForUuidOrder(String physAddr, String stsAddr) throws Exception {
        World serverWorld = createHeadlessWorld(false, 0);
        TileEntityScreenT4 phys = createPhysicalScreenT4(serverWorld, 10, 64, 10, 160, 128);
        MockRackHolder rackHolder = new MockRackHolder(serverWorld, 12, 64, 10);
        SmartTerminalServer sts = createSmartTerminalServer(rackHolder, 0, stsAddr, "kbd-" + stsAddr);
        // Deliberately start STS at a different resolution to verify 1:1 mirror alignment to primary!
        sts.getBuffer()
            .setResolution(320, 240);

        GraphicsAcceleratorEnvironment gfxEnv = new GraphicsAcceleratorEnvironment(null);
        CoexistenceMachineEnv env = new CoexistenceMachineEnv(buildMinimalRv64SpinKernel());
        env.addComponent("gfx-card-1", GraphicsAcceleratorEnvironment.COMPONENT_NAME, gfxEnv);
        env.addComponent(stsAddr, SmartTerminalServer.COMPONENT_NAME, sts);
        env.addComponent(physAddr, TileEntityScreenT4.COMPONENT_NAME, phys);

        RiscVArchitecture arch = createTestArch(env.machine);
        try {
            bootArchToLinux(arch);

            // Physical screen MUST always be primary regardless of UUID lexicographic order!
            assertSame("Physical TileEntityScreenT4 must always be primary", phys, arch.getAttachedScreenT4Host());
            assertSame(phys, arch.getAttachedScreenT4());
            assertEquals(1, arch.getMirroredScreenT4Hosts().size());
            assertSame("SmartTerminalServer must be attached as mirror", sts, arch.getMirroredScreenT4Hosts().get(0));

            // Shared InputListener & active VM state on BOTH hosts.
            assertNotNull(phys.getInputListener());
            assertSame("Primary and mirror must share the same InputListener", phys.getInputListener(),
                sts.getInputListener());
            assertTrue(phys.isClientVmActive());
            assertTrue(sts.isClientVmActive());

            // Mirror buffer resolution aligned 1:1 to primary.
            assertEquals(160, sts.getBuffer().getWidth());
            assertEquals(128, sts.getBuffer().getHeight());

            // Turbo streaming enabled on BOTH primary and mirror, and toggles synchronously via riscv_gpu!
            assertTrue(phys.isTurboStreamingEnabled());
            assertTrue(sts.isTurboStreamingEnabled());
            gfxEnv.setTurboModeInternal(false);
            assertFalse("Turbo disable must propagate to physical primary", phys.isTurboStreamingEnabled());
            assertFalse("Turbo disable must propagate to SmartTerminalServer mirror", sts.isTurboStreamingEnabled());
            gfxEnv.setTurboModeInternal(true);
            assertTrue("Turbo enable must propagate to physical primary", phys.isTurboStreamingEnabled());
            assertTrue("Turbo enable must propagate to SmartTerminalServer mirror", sts.isTurboStreamingEnabled());

            // Text mode fan-out: feed output and sync -> BOTH buffers receive identical rendered text pixels!
            OcConsoleBridge bridge = getConsoleBridge(arch);
            assertNotNull(bridge);
            bridge.feedOutput("HELLO DUAL DISPLAY\r\n".getBytes(StandardCharsets.US_ASCII), null);
            assertTrue(arch.syncT4DisplayOnServerThread());
            assertBuffersIdentical("Text mode pixels must match identically on physical T4 and STS mirror",
                phys.getBuffer(), sts.getBuffer());
            assertTrue("Text pixels must be non-black on physical T4", hasNonBlackPixels(phys.getBuffer()));

            // FramebufferDevice pixel mode fan-out
            phys.getBuffer()
                .setDisplayMode(ScreenT4Buffer.MODE_PIXEL);
            FramebufferDevice fb = arch.getFramebuffer();
            assertNotNull(fb);
            fb.write32((long) (10 * fb.getWidth() + 12) * 4L, 0x0012_3456);
            fb.write32((long) (40 * fb.getWidth() + 50) * 4L, 0x00AB_CDEF);
            assertTrue(arch.syncT4DisplayOnServerThread());
            assertEquals(0x123456, phys.getBuffer().getPixel(12, 10));
            assertEquals(0x123456, sts.getBuffer().getPixel(12, 10));
            assertEquals(0xABCDEF, phys.getBuffer().getPixel(50, 40));
            assertEquals(0xABCDEF, sts.getBuffer().getPixel(50, 40));
            assertTrue(phys.isClientPixelModeActive());
            assertTrue(sts.isClientPixelModeActive());

            // VirtioGpuDevice pixel mode fan-out (verify multi-target syncDirtyTo directly too)
            VirtioGpuDevice vgpu = arch.getVirtioGpu();
            assertNotNull(vgpu);
            ScreenT4Buffer vgpuBufA = new ScreenT4Buffer(160, 128);
            ScreenT4Buffer vgpuBufB = new ScreenT4Buffer(160, 128);
            seedVirtioGpuPresentedFrame(vgpu, 160, 128, 0x0033_99CC, 0x00EE_4411);
            int vgpuCopied = vgpu.syncDirtyTo(new ScreenT4Buffer[] { vgpuBufA, vgpuBufB },
                new boolean[] { false, false });
            assertTrue(vgpuCopied > 0);
            assertBuffersIdentical("VirtioGpuDevice multi-target sync must copy identical pixels to both buffers",
                vgpuBufA, vgpuBufB);
            assertEquals(0x3399CC, vgpuBufA.getPixel(5, 5));
            assertEquals(0xEE4411, vgpuBufB.getPixel(64, 64));

            // GfxAccelDevice pixel mode fan-out through RiscVArchitecture.syncT4DisplayOnServerThread()
            GfxAccelDevice gfx = arch.getGfxAccel();
            assertNotNull(gfx);
            gfx.clear(0xFF224466);
            gfx.fillRect(16, 16, 32, 32, 0xFFFF8800, false);
            gfx.present(false);
            assertTrue(arch.syncT4DisplayOnServerThread());
            assertEquals(0x224466, phys.getBuffer().getPixel(4, 4));
            assertEquals(0x224466, sts.getBuffer().getPixel(4, 4));
            assertEquals(0xFF8800, phys.getBuffer().getPixel(24, 24));
            assertEquals(0xFF8800, sts.getBuffer().getPixel(24, 24));

            // Input routing: switch back to text mode and verify keyboard + clipboard from BOTH physical and STS
            // deliver bytes into the VM's UART RX queue!
            phys.getBuffer()
                .setDisplayMode(ScreenT4Buffer.MODE_TEXT);
            arch.syncT4DisplayOnServerThread();
            assertFalse(phys.isClientPixelModeActive());
            assertFalse(sts.isClientPixelModeActive());

            int rxBefore = arch.getUart()
                .getRxCount();
            phys.getInputListener()
                .onKeyEvent(30, 30, 'a', true, 0);
            sts.handleRemoteTerminalInput(null, PacketScreenT4Input.TYPE_KEY_DOWN, 48, 0, 'b', (byte) 0);
            sts.handleRemoteTerminalClipboard(null, "XY", true, true);
            assertTrue("Both physical T4 and STS mirror inputs must reach VM console",
                arch.getUart().getRxCount() >= rxBefore + 4);

            // Live resolution change on primary propagates automatically to mirror!
            phys.getBuffer()
                .setResolution(256, 192);
            arch.syncT4DisplayOnServerThread();
            assertEquals(256, sts.getBuffer().getWidth());
            assertEquals(192, sts.getBuffer().getHeight());
        } finally {
            arch.close();
        }
    }

    // -------------------------------------------------------------------------
    // 2. Hot-Plug, Hot-Unplug, Sticky Primary, Promotion/Demotion & Headless Rack
    // -------------------------------------------------------------------------

    @Test
    public void testHotPlugHotUnplugStickyPrimaryAndHeadlessRackLifecycle() throws Exception {
        World serverWorld = createHeadlessWorld(false, 0);
        String phys1Addr = "ffff0000-0000-0000-0000-000000000001";
        String phys2Addr = "00000000-0000-0000-0000-000000000000";
        String stsAddr = "00000000-0000-0000-0000-000000000001";

        TileEntityScreenT4 phys1 = createPhysicalScreenT4(serverWorld, 1, 64, 1, 160, 128);
        TileEntityScreenT4 phys2 = createPhysicalScreenT4(serverWorld, 5, 64, 1, 160, 128);
        MockRackHolder rackHolder = new MockRackHolder(serverWorld, 10, 64, 1);
        SmartTerminalServer sts = createSmartTerminalServer(rackHolder, 0, stsAddr, "kbd-sts-hotplug");

        GraphicsAcceleratorEnvironment gfxEnv = new GraphicsAcceleratorEnvironment(null);
        CoexistenceMachineEnv env = new CoexistenceMachineEnv(buildMinimalRv64SpinKernel());
        env.addComponent("gfx-1", GraphicsAcceleratorEnvironment.COMPONENT_NAME, gfxEnv);
        env.addComponent(phys1Addr, TileEntityScreenT4.COMPONENT_NAME, phys1);

        RiscVArchitecture arch = createTestArch(env.machine);
        try {
            bootArchToLinux(arch);
            assertSame(phys1, arch.getAttachedScreenT4Host());
            assertTrue(arch.getMirroredScreenT4Hosts().isEmpty());

            // Present a static GfxAccel frame on phys1 and drain phys1's dirty tiles.
            GfxAccelDevice gfx = arch.getGfxAccel();
            assertNotNull(gfx);
            gfx.clear(0xFF115599);
            gfx.fillRect(0, 0, 32, 32, 0xFFDD4422, false);
            gfx.present(false);
            arch.syncT4DisplayOnServerThread();
            assertEquals(0xDD4422, phys1.getBuffer().getPixel(8, 8));
            assertEquals(0x115599, phys1.getBuffer().getPixel(80, 80));
            // Drain phys1 dirty bits so we can verify hot-plugging STS does NOT force-repaint phys1!
            phys1.getBuffer()
                .drainStreamDirtyBits(null);

            // Step A: Hot-plug lower-UUID SmartTerminalServer onto running VM!
            env.addComponent(stsAddr, SmartTerminalServer.COMPONENT_NAME, sts);
            arch.syncT4DisplayOnServerThread();

            assertSame("Lower-UUID SmartTerminalServer must NEVER evict physical T4", phys1,
                arch.getAttachedScreenT4Host());
            assertEquals(1, arch.getMirroredScreenT4Hosts().size());
            assertSame(sts, arch.getMirroredScreenT4Hosts().get(0));
            assertNotNull("Physical T4 must keep its InputListener", phys1.getInputListener());
            assertSame(phys1.getInputListener(), sts.getInputListener());
            assertTrue("Turbo must immediately activate on hot-plugged STS", sts.isTurboStreamingEnabled());
            // Physical screen must NOT have been cleared or needlessly repainted!
            assertEquals(0xDD4422, phys1.getBuffer().getPixel(8, 8));
            assertNull("Already-synced primary must NOT get a redundant full-frame repaint on mirror hot-plug",
                phys1.getBuffer().drainStreamDirtyBits(null));
            // Newly hot-plugged STS MUST immediately receive full-frame catch-up!
            assertEquals(0xDD4422, sts.getBuffer().getPixel(8, 8));
            assertEquals(0x115599, sts.getBuffer().getPixel(80, 80));

            // Step B: Hot-plug a second physical T4 screen with an even LOWER UUID -> phys1 stays sticky!
            env.addComponent(phys2Addr, TileEntityScreenT4.COMPONENT_NAME, phys2);
            arch.syncT4DisplayOnServerThread();
            assertSame("Currently attached physical T4 must stay sticky against lower-UUID physical T4", phys1,
                arch.getAttachedScreenT4Host());
            assertNull("Second physical T4 must not be hijacked as a mirror", phys2.getInputListener());
            env.removeComponent(phys2Addr);

            // Step C: Hot-unplug SmartTerminalServer -> phys1 untouched, STS cleanly cleared & detached!
            env.removeComponent(stsAddr);
            arch.syncT4DisplayOnServerThread();
            assertSame(phys1, arch.getAttachedScreenT4Host());
            assertTrue(arch.getMirroredScreenT4Hosts().isEmpty());
            assertEquals(0xDD4422, phys1.getBuffer().getPixel(8, 8));
            assertNull("Removed STS must have its InputListener cleared", sts.getInputListener());
            assertFalse("Removed STS must have Turbo disabled", sts.isTurboStreamingEnabled());
            assertEquals("Removed STS buffer must be cleared to black", 0x000000, sts.getBuffer().getPixel(8, 8));

            // Step D: Re-plug STS, then hot-unplug physical T4 -> STS promotes to primary WITHOUT blanking!
            env.addComponent(stsAddr, SmartTerminalServer.COMPONENT_NAME, sts);
            arch.syncT4DisplayOnServerThread();
            assertEquals(0xDD4422, sts.getBuffer().getPixel(8, 8));

            env.removeComponent(phys1Addr);
            arch.syncT4DisplayOnServerThread();
            assertSame("STS must cleanly promote to primary when physical T4 unplugs", sts,
                arch.getAttachedScreenT4Host());
            assertTrue(arch.getMirroredScreenT4Hosts().isEmpty());
            assertEquals("Promoted STS must NOT be blanked", 0xDD4422, sts.getBuffer().getPixel(8, 8));
            assertNull("Removed physical T4 must have InputListener cleared", phys1.getInputListener());
            assertEquals("Removed physical T4 must be cleared to black", 0x000000, phys1.getBuffer().getPixel(8, 8));

            // Step E: Re-plug physical T4 while STS is primary -> physical promotes back, STS mirrors without blanking!
            env.addComponent(phys1Addr, TileEntityScreenT4.COMPONENT_NAME, phys1);
            arch.syncT4DisplayOnServerThread();
            assertSame("Re-plugged physical T4 must promote back to primary", phys1, arch.getAttachedScreenT4Host());
            assertEquals(1, arch.getMirroredScreenT4Hosts().size());
            assertSame(sts, arch.getMirroredScreenT4Hosts().get(0));
            assertEquals("Re-plugged physical T4 must immediately catch up", 0xDD4422, phys1.getBuffer().getPixel(8, 8));
            assertEquals("Demoted STS must continue mirroring without blanking", 0xDD4422,
                sts.getBuffer().getPixel(8, 8));

            // Step F: Multi-VM ownership guard — a second VM on the same network must NOT hijack phys1 or sts!
            CoexistenceMachineEnv envB = new CoexistenceMachineEnv(buildMinimalRv64SpinKernel());
            envB.addComponent("gfx-2", GraphicsAcceleratorEnvironment.COMPONENT_NAME,
                new GraphicsAcceleratorEnvironment(null));
            envB.addComponent(phys1Addr, TileEntityScreenT4.COMPONENT_NAME, phys1);
            envB.addComponent(stsAddr, SmartTerminalServer.COMPONENT_NAME, sts);
            RiscVArchitecture archB = createTestArch(envB.machine);
            try {
                bootArchToLinux(archB);
                archB.syncT4DisplayOnServerThread();
                assertNull("Second VM must NOT hijack primary owned by first VM", archB.getAttachedScreenT4Host());
                assertTrue("Second VM must NOT hijack mirror owned by first VM",
                    archB.getMirroredScreenT4Hosts().isEmpty());
                assertSame("First VM must retain ownership of physical T4", phys1, arch.getAttachedScreenT4Host());
                assertEquals(0xDD4422, phys1.getBuffer().getPixel(8, 8));
                assertEquals(0xDD4422, sts.getBuffer().getPixel(8, 8));
            } finally {
                archB.close();
            }
        } finally {
            arch.close();
        }

        // Clean shutdown must have detached & cleared BOTH primary and mirror!
        assertNull(phys1.getInputListener());
        assertNull(sts.getInputListener());
        assertEquals(0x000000, phys1.getBuffer().getPixel(8, 8));
        assertEquals(0x000000, sts.getBuffer().getPixel(8, 8));

        // Step G: Headless Rack (SmartTerminalServer ONLY, no physical T4) works standalone identically!
        SmartTerminalServer headlessSts = createSmartTerminalServer(rackHolder, 1, "sts-headless-1", "kbd-headless-1");
        headlessSts.getBuffer()
            .setResolution(160, 128);
        CoexistenceMachineEnv headlessEnv = new CoexistenceMachineEnv(buildMinimalRv64SpinKernel());
        headlessEnv.addComponent("gfx-headless", GraphicsAcceleratorEnvironment.COMPONENT_NAME,
            new GraphicsAcceleratorEnvironment(null));
        headlessEnv.addComponent("sts-headless-1", SmartTerminalServer.COMPONENT_NAME, headlessSts);
        RiscVArchitecture headlessArch = createTestArch(headlessEnv.machine);
        try {
            bootArchToLinux(headlessArch);
            assertSame(headlessSts, headlessArch.getAttachedScreenT4Host());
            assertTrue(headlessArch.getMirroredScreenT4Hosts().isEmpty());
            assertNotNull(headlessSts.getInputListener());
            headlessArch.getGfxAccel()
                .clear(0xFF44AA88);
            headlessArch.getGfxAccel()
                .present(false);
            headlessArch.syncT4DisplayOnServerThread();
            assertEquals(0x44AA88, headlessSts.getBuffer().getPixel(10, 10));
        } finally {
            headlessArch.close();
        }
    }

    // -------------------------------------------------------------------------
    // 3. Multi-Consumer Safe ScreenT4DirectSwapchain + Dual Swapchain Fan-Out
    // -------------------------------------------------------------------------

    @Test
    public void testMultiConsumerDirectSwapchainNoStealingAndCulledCatchUp() throws Exception {
        ScreenT4DirectSwapchain swap = new ScreenT4DirectSwapchain();
        final int w = 64;
        final int h = 64;
        int[] frame = new int[w * h];

        ScreenT4DirectSwapchain.ClaimedFrame outWorld = new ScreenT4DirectSwapchain.ClaimedFrame();
        ScreenT4DirectSwapchain.ClaimedFrame outTerm = new ScreenT4DirectSwapchain.ClaimedFrame();

        // Consumer state simulating TileEntityScreenT4Renderer (T_world) and GuiSmartTerminal (T_term)
        long worldSeq = -1L;
        int worldResGen = -1;
        long termSeq = -1L;
        int termResGen = -1;

        // Frame 1: initial publish -> both consumers claim full frame [0..h-1]
        Arrays.fill(frame, 0xFF112233);
        swap.publishFrame(frame, w, h, 0, h - 1);

        assertTrue(swap.claimFrame(outWorld, worldSeq, worldResGen, true));
        assertEquals(0, outWorld.dirtyMinY);
        assertEquals(h - 1, outWorld.dirtyMaxY);
        assertEquals(1L, outWorld.frameSeq);
        assertEquals(0xFF112233, outWorld.pixels[0]);
        worldSeq = outWorld.frameSeq;
        worldResGen = outWorld.resGen;

        assertTrue("Second consumer must also receive Frame 1 without stealing",
            swap.claimFrame(outTerm, termSeq, termResGen, true));
        assertEquals(0, outTerm.dirtyMinY);
        assertEquals(h - 1, outTerm.dirtyMaxY);
        assertEquals(1L, outTerm.frameSeq);
        assertEquals(0xFF112233, outTerm.pixels[0]);
        termSeq = outTerm.frameSeq;
        termResGen = outTerm.resGen;

        // Idle: neither consumer should re-upload when no new frame was published
        assertFalse(swap.claimFrame(outWorld, worldSeq, worldResGen, false));
        assertFalse(swap.claimFrame(outTerm, termSeq, termResGen, false));

        // Frame 2: partial dirty band [16..31] -> BOTH consumers receive exact partial [16..31]!
        for (int y = 16; y <= 31; y++) {
            Arrays.fill(frame, y * w, (y + 1) * w, 0xFF4488CC);
        }
        swap.publishFrame(frame, w, h, 16, 31);

        assertTrue(swap.claimFrame(outWorld, worldSeq, worldResGen, false));
        assertEquals(16, outWorld.dirtyMinY);
        assertEquals(31, outWorld.dirtyMaxY);
        assertEquals(2L, outWorld.frameSeq);
        assertEquals(0xFF4488CC, outWorld.pixels[20 * w]);
        worldSeq = outWorld.frameSeq;
        worldResGen = outWorld.resGen;

        assertTrue("GuiSmartTerminal must receive the exact same partial dirty band [16..31]",
            swap.claimFrame(outTerm, termSeq, termResGen, false));
        assertEquals(16, outTerm.dirtyMinY);
        assertEquals(31, outTerm.dirtyMaxY);
        assertEquals(2L, outTerm.frameSeq);
        assertEquals(0xFF4488CC, outTerm.pixels[20 * w]);
        termSeq = outTerm.frameSeq;
        termResGen = outTerm.resGen;

        // Coalesced frames 3 + 4 before either consumer reads -> BOTH get union [8..55]!
        swap.publishFrame(frame, w, h, 8, 15);
        for (int y = 48; y <= 55; y++) {
            Arrays.fill(frame, y * w, (y + 1) * w, 0xFF99CC33);
        }
        swap.publishFrame(frame, w, h, 48, 55);

        assertTrue(swap.claimFrame(outTerm, termSeq, termResGen, false));
        assertEquals(8, outTerm.dirtyMinY);
        assertEquals(55, outTerm.dirtyMaxY);
        assertEquals(4L, outTerm.frameSeq);
        termSeq = outTerm.frameSeq;
        termResGen = outTerm.resGen;

        assertTrue(swap.claimFrame(outWorld, worldSeq, worldResGen, false));
        assertEquals(8, outWorld.dirtyMinY);
        assertEquals(55, outWorld.dirtyMaxY);
        assertEquals(4L, outWorld.frameSeq);
        worldSeq = outWorld.frameSeq;
        worldResGen = outWorld.resGen;

        // Simulate player facing away (T_world culled) while GuiSmartTerminal consumes 10 frames!
        for (int i = 0; i < 10; i++) {
            int color = 0xFF000000 | (0x101010 * (i + 1));
            int bandY = (i * 4) % h;
            Arrays.fill(frame, bandY * w, (bandY + 4) * w, color);
            swap.publishFrame(frame, w, h, bandY, bandY + 3);

            assertTrue(swap.claimFrame(outTerm, termSeq, termResGen, false));
            assertEquals(bandY, outTerm.dirtyMinY);
            assertEquals(bandY + 3, outTerm.dirtyMaxY);
            termSeq = outTerm.frameSeq;
            termResGen = outTerm.resGen;
        }
        // Now GuiSmartTerminal closes and player looks back at physical screen with ZERO new frames published!
        assertTrue("Culled T_world must immediately catch up to latest frame without waiting for new publish",
            swap.claimFrame(outWorld, worldSeq, worldResGen, false));
        assertEquals("Culled consumer behind by >1 frame must get full catch-up band [0..h-1]", 0, outWorld.dirtyMinY);
        assertEquals(h - 1, outWorld.dirtyMaxY);
        assertEquals(termSeq, outWorld.frameSeq);
        assertEquals(0xFFA0A0A0, outWorld.pixels[36 * w]);
        worldSeq = outWorld.frameSeq;
        worldResGen = outWorld.resGen;

        // Idle again -> both return false
        assertFalse(swap.claimFrame(outWorld, worldSeq, worldResGen, false));
        assertFalse(swap.claimFrame(outTerm, termSeq, termResGen, false));

        // Deactivate + re-publish increments resGen and forces full upload on both consumers
        swap.deactivate();
        assertFalse(swap.claimFrame(outWorld, worldSeq, worldResGen, false));
        Arrays.fill(frame, 0xFF556677);
        swap.publishFrame(frame, w, h, 4, 8);
        assertTrue(swap.claimFrame(outWorld, worldSeq, worldResGen, false));
        assertEquals(0, outWorld.dirtyMinY);
        assertEquals(h - 1, outWorld.dirtyMaxY);
        assertTrue(outWorld.resGen != worldResGen);

        // Singleplayer dual direct swapchain fan-out: both physical T4 & STS receive live frames!
        SmartTerminalManager.setIntegratedSingleplayerOverrideForTest(Boolean.TRUE);
        World serverWorld = createHeadlessWorld(false, 0);
        TileEntityScreenT4 phys = createSingleplayerPhysicalScreenT4(serverWorld, 20, 64, 20, 128, 128);
        MockRackHolder rackHolder = new MockRackHolder(serverWorld, 22, 64, 20);
        SmartTerminalServer sts = createSmartTerminalServer(rackHolder, 0, "0000-sts-sp", "kbd-sts-sp");
        CoexistenceMachineEnv env = new CoexistenceMachineEnv(buildMinimalRv64SpinKernel());
        env.addComponent("gfx-sp", GraphicsAcceleratorEnvironment.COMPONENT_NAME,
            new GraphicsAcceleratorEnvironment(null));
        env.addComponent("0000-sts-sp", SmartTerminalServer.COMPONENT_NAME, sts);
        env.addComponent("ffff-phys-sp", TileEntityScreenT4.COMPONENT_NAME, phys);

        RiscVArchitecture arch = createTestArch(env.machine);
        try {
            bootArchToLinux(arch);
            arch.getGfxAccel()
                .clear(0xFF773399);
            arch.getGfxAccel()
                .present(false);
            arch.syncT4DisplayOnServerThread();

            ScreenT4DirectSwapchain scPhys = phys.getDirectSwapchain();
            ScreenT4DirectSwapchain scSts = sts.getDirectSwapchain();
            assertNotNull(scPhys);
            assertNotNull(scSts);
            assertTrue("Physical direct swapchain must be active", scPhys.isActive());
            assertTrue("Mirrored STS direct swapchain must be active", scSts.isActive());

            ScreenT4DirectSwapchain.ClaimedFrame cfPhys = new ScreenT4DirectSwapchain.ClaimedFrame();
            ScreenT4DirectSwapchain.ClaimedFrame cfSts = new ScreenT4DirectSwapchain.ClaimedFrame();
            assertTrue(scPhys.claimFrame(cfPhys, -1L, -1, true));
            assertTrue(scSts.claimFrame(cfSts, -1L, -1, true));
            assertEquals(0xFF773399, cfPhys.pixels[10 * cfPhys.width + 10]);
            assertEquals(0xFF773399, cfSts.pixels[10 * cfSts.width + 10]);
        } finally {
            arch.close();
        }
    }

    // -------------------------------------------------------------------------
    // 4. OcConsoleBridge Multi-Host Fast-Scroll & Dirty Preservation
    // -------------------------------------------------------------------------

    @Test
    public void testOcConsoleBridgeMultiHostFastScrollAndDirtyPreservation() throws Exception {
        World serverWorld = createHeadlessWorld(false, 0);
        // 20 cols x 4 rows => 160x64 pixels (exact 8x16 fit for fast-scroll)
        TileEntityScreenT4 phys = createPhysicalScreenT4(serverWorld, 0, 64, 0, 160, 64);
        MockRackHolder rackHolder = new MockRackHolder(serverWorld, 2, 64, 0);
        SmartTerminalServer sts = createSmartTerminalServer(rackHolder, 0, "sts-bridge-1", "kbd-bridge-1");
        sts.getBuffer()
            .setResolution(160, 64);

        OcConsoleBridge bridge = new OcConsoleBridge(20, 4);
        List<IScreenT4Host> hosts = Arrays.<IScreenT4Host>asList(phys, sts);

        // Initial lines with consumeDirty = false (simulating classic OC screen present!)
        bridge.feedOutput("LINE1\r\nLINE2\r\nLINE3\r\nLINE4".getBytes(StandardCharsets.US_ASCII), null);
        assertTrue(bridge.flushToScreenT4Hosts(hosts, false, null, false));
        assertTrue("consumeDirty=false must preserve dirtyRows for classic OC GPU flush", bridge.hasDirtyRows());
        assertBuffersIdentical("Initial text flush must produce identical buffers on both hosts", phys.getBuffer(),
            sts.getBuffer());

        // Clear dirty bits on both T4 buffers and simulate classic OC GPU consuming dirty rows
        phys.getBuffer()
            .drainStreamDirtyBits(null);
        sts.getBuffer()
            .drainStreamDirtyBits(null);
        // Now write a single character on row 0 (cursor move + single row edit) with consumeDirty=true
        bridge.feedOutput("\u001b[1;1HZ".getBytes(StandardCharsets.US_ASCII), null);
        assertTrue(bridge.flushToScreenT4Hosts(hosts, false, null, true));
        assertFalse("consumeDirty=true must clear dirtyRows once after updating all hosts", bridge.hasDirtyRows());
        assertBuffersIdentical("Incremental edit must match identically on both hosts", phys.getBuffer(),
            sts.getBuffer());

        // Verify neither host triggered a redundant full-screen repaint!
        // Only row 0 (y=0..15, tile row 0) and old cursor row 3 (y=48..63, tile row 1) were touched;
        // check on a pure single-row edit on row 0 without cursor row jump:
        phys.getBuffer()
            .drainStreamDirtyBits(null);
        sts.getBuffer()
            .drainStreamDirtyBits(null);
        bridge.feedOutput("\u001b[1;2HQ".getBytes(StandardCharsets.US_ASCII), null);
        assertTrue(bridge.flushToScreenT4Hosts(hosts, false, null, true));
        long[] physDirty = phys.getBuffer()
            .drainStreamDirtyBits(null);
        long[] stsDirty = sts.getBuffer()
            .drainStreamDirtyBits(null);
        assertNotNull(physDirty);
        assertNotNull(stsDirty);
        assertArrayEquals("Both hosts must dirty the exact same minimal tile subset", physDirty, stsDirty);
        // Total tiles for 160x64 is 5x2 = 10 tiles; row 0 only touches top tile row (<= 5 tiles, NOT all 10!)
        assertTrue("Per-buffer T4TargetState must prevent full-screen repaint on alternating multi-host flushes",
            Long.bitCount(physDirty[0]) <= 5);

        // Full-screen scroll by 1 line (cursor on bottom row 4 -> newline triggers pendingFullScrollUp = 1)
        bridge.feedOutput("\u001b[4;1H\r\nLINE5".getBytes(StandardCharsets.US_ASCII), null);
        assertTrue(bridge.flushToScreenT4Hosts(hosts, false, null, false));
        assertTrue("consumeDirty=false must preserve scroll/dirty state for classic GPU", bridge.hasDirtyRows());
        assertBuffersIdentical("Fast-scroll must produce identical pixels on both hosts", phys.getBuffer(),
            sts.getBuffer());
        // Consume once cleanly
        assertTrue(bridge.flushToScreenT4Hosts(hosts, false, null, true));
        assertFalse(bridge.hasDirtyRows());

        // Hot-plug a 3rd host onto a static console with forceFullPerHost = [false, false, true]:
        // Hosts 1 & 2 must NOT be dirtied, while Host 3 catches up to identical pixels!
        SmartTerminalServer sts3 = createSmartTerminalServer(rackHolder, 1, "sts-bridge-3", "kbd-bridge-3");
        sts3.getBuffer()
            .setResolution(160, 64);
        phys.getBuffer()
            .drainStreamDirtyBits(null);
        sts.getBuffer()
            .drainStreamDirtyBits(null);

        List<IScreenT4Host> threeHosts = Arrays.<IScreenT4Host>asList(phys, sts, sts3);
        assertTrue(bridge.flushToScreenT4Hosts(threeHosts, false, new boolean[] { false, false, true }, true));
        assertNull("Already-synced host 1 must not repaint on host 3 catch-up", phys.getBuffer()
            .drainStreamDirtyBits(null));
        assertNull("Already-synced host 2 must not repaint on host 3 catch-up", sts.getBuffer()
            .drainStreamDirtyBits(null));
        assertBuffersIdentical("Host 3 must catch up identically to primary", phys.getBuffer(), sts3.getBuffer());
    }

    // -------------------------------------------------------------------------
    // 5. Classic OC T1-T3 Physical Screen Preference + SmartTerminalServer Co-Existence
    // -------------------------------------------------------------------------

    @Test
    public void testClassicOcScreenPhysicalPreferenceAndSmartTerminalCoexistence() throws Exception {
        World serverWorld = createHeadlessWorld(false, 0);
        String termServerAddr = "00000000-0000-0000-0000-000000000001";
        String physClassicAddr = "ffffffff-0000-0000-0000-000000000002";
        String stsAddr = "00000000-0000-0000-0000-000000000003";

        // Mock a classic OC physical TileEntity screen wrapper (exposing host() -> TileEntity)
        // and a vanilla OC Rack TerminalServer wrapper (exposing host() -> RackMountable).
        TileEntity physicalScreenTe = createStubTileEntity(serverWorld);
        RackMountable vanillaTerminalServer = createStubRackMountable();
        Object physicalTextBufferHost = new MockTextBufferWrapper(physicalScreenTe);
        Object terminalServerTextBufferHost = new MockTextBufferWrapper(vanillaTerminalServer);

        MockRackHolder rackHolder = new MockRackHolder(serverWorld, 4, 64, 4);
        SmartTerminalServer sts = createSmartTerminalServer(rackHolder, 0, stsAddr, "kbd-sts-classic");
        sts.getBuffer()
            .setResolution(160, 128);

        CoexistenceMachineEnv env = new CoexistenceMachineEnv(buildMinimalRv64SpinKernel());
        env.enableClassicGpu("gpu-classic-1", 80, 25);
        // Deliberately insert TerminalServer FIRST and with a LOWER UUID than physical OC screen!
        env.addComponent(termServerAddr, "screen", terminalServerTextBufferHost);
        env.addComponent(physClassicAddr, "screen", physicalTextBufferHost);
        env.addComponent(stsAddr, SmartTerminalServer.COMPONENT_NAME, sts);

        RiscVArchitecture arch = createTestArch(env.machine);
        try {
            bootArchToLinux(arch);

            // Feed text and run both Phase.START (T4 sync) and Phase.END (classic GPU flush)
            OcConsoleBridge bridge = getConsoleBridge(arch);
            assertNotNull(bridge);
            bridge.feedOutput("CLASSIC PLUS SMART TERMINAL\r\n".getBytes(StandardCharsets.US_ASCII), null);
            arch.syncT4DisplayOnServerThread();
            assertTrue("Dirty rows must remain available for classic OC screen after T4 sync", bridge.hasDirtyRows());
            arch.flushPendingConsoleOnServerThread();

            // Physical OC classic screen MUST win over lower-UUID Rack TerminalServer!
            assertEquals("Physical OC T1-T3 screen must be preferred over Rack TerminalServer", physClassicAddr,
                env.classicGpuBoundScreen);
            assertEquals(physClassicAddr, bridge.getBoundScreenAddress());
            assertTrue("Classic OC GPU must receive rendered text rows without drops",
                env.classicGpuSetCalls.get() > 0);
            assertTrue("Classic OC GPU must receive the printed text string",
                env.classicGpuTextLog.toString().contains("CLASSIC PLUS SMART TERMINAL"));
            assertTrue("SmartTerminalServer must simultaneously render the same text output",
                hasNonBlackPixels(sts.getBuffer()));
            assertFalse("Dirty rows must be consumed after classic OC GPU flush", bridge.hasDirtyRows());
        } finally {
            arch.close();
        }

        // Verify fallback when ONLY a Rack TerminalServer classic "screen" exists (no physical OC screen)
        CoexistenceMachineEnv rackOnlyEnv = new CoexistenceMachineEnv(buildMinimalRv64SpinKernel());
        rackOnlyEnv.enableClassicGpu("gpu-classic-2", 80, 25);
        rackOnlyEnv.addComponent(termServerAddr, "screen", terminalServerTextBufferHost);
        RiscVArchitecture rackOnlyArch = createTestArch(rackOnlyEnv.machine);
        try {
            bootArchToLinux(rackOnlyArch);
            OcConsoleBridge bridge = getConsoleBridge(rackOnlyArch);
            bridge.feedOutput("RACK TERMINAL FALLBACK\r\n".getBytes(StandardCharsets.US_ASCII), null);
            rackOnlyArch.flushPendingConsoleOnServerThread();
            assertEquals("When no physical OC screen exists, Rack TerminalServer fallback must still bind",
                termServerAddr, rackOnlyEnv.classicGpuBoundScreen);
            assertTrue(rackOnlyEnv.classicGpuTextLog.toString().contains("RACK TERMINAL FALLBACK"));
        } finally {
            rackOnlyArch.close();
        }
    }

    // -------------------------------------------------------------------------
    // Test Helpers & Headless Fixtures
    // -------------------------------------------------------------------------

    public static final class MockTextBufferWrapper implements Environment {

        private final Object hostObj;

        public MockTextBufferWrapper(Object hostObj) {
            this.hostObj = hostObj;
        }

        public Object host() {
            return hostObj;
        }

        @Override
        public Node node() {
            return null;
        }

        @Override
        public void onConnect(Node node) {}

        @Override
        public void onDisconnect(Node node) {}

        @Override
        public void onMessage(Message message) {}
    }

    private static void assertBuffersIdentical(String msg, ScreenT4Buffer a, ScreenT4Buffer b) {
        assertEquals(msg + " (width)", a.getWidth(), b.getWidth());
        assertEquals(msg + " (height)", a.getHeight(), b.getHeight());
        int w = a.getWidth();
        int h = a.getHeight();
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int pa = a.getPixel(x, y);
                int pb = b.getPixel(x, y);
                if (pa != pb) {
                    assertEquals(msg + " at (" + x + "," + y + ")", pa, pb);
                }
            }
        }
    }

    private static boolean hasNonBlackPixels(ScreenT4Buffer buf) {
        int w = buf.getWidth();
        int h = buf.getHeight();
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                if (buf.getPixel(x, y) != 0) {
                    return true;
                }
            }
        }
        return false;
    }

    private static OcConsoleBridge getConsoleBridge(RiscVArchitecture arch) throws Exception {
        Field f = RiscVArchitecture.class.getDeclaredField("consoleBridge");
        f.setAccessible(true);
        return (OcConsoleBridge) f.get(arch);
    }

    private static void seedVirtioGpuPresentedFrame(VirtioGpuDevice gpu, int w, int h, int bgRgb, int patchRgb)
        throws Exception {
        int[] pixels = new int[w * h];
        Arrays.fill(pixels, 0xFF00_0000 | (bgRgb & 0x00FF_FFFF));
        for (int y = 60; y < 72; y++) {
            for (int x = 60; x < 72; x++) {
                pixels[y * w + x] = 0xFF00_0000 | (patchRgb & 0x00FF_FFFF);
            }
        }
        int tx = (w + 31) >>> 5;
        int ty = (h + 31) >>> 5;
        int words = ((tx * ty) + 63) >>> 6;
        long[] dirtyBits = new long[words];
        Arrays.fill(dirtyBits, -1L);
        setPrivateField(gpu, "presentedPixels", pixels);
        setPrivateField(gpu, "presentedW", Integer.valueOf(w));
        setPrivateField(gpu, "presentedH", Integer.valueOf(h));
        setPrivateField(gpu, "presentedValid", Boolean.TRUE);
        setPrivateField(gpu, "dirtyTilesX", Integer.valueOf(tx));
        setPrivateField(gpu, "dirtyTilesY", Integer.valueOf(ty));
        setPrivateField(gpu, "dirtyTiles", dirtyBits);
        setPrivateField(gpu, "hasDirtyRegion", Boolean.TRUE);
        setPrivateField(gpu, "fullDirty", Boolean.TRUE);
    }

    private static void setPrivateField(Object target, String fieldName, Object value) throws Exception {
        Field f = target.getClass()
            .getDeclaredField(fieldName);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static RiscVArchitecture createTestArch(Machine machine) {
        RiscVArchitecture arch = new RiscVArchitecture(machine) {

            @Override
            protected int computeMemoryBytes(Iterable<ItemStack> components) {
                return 32 * 1024 * 1024;
            }
        };
        arch.recomputeMemory(Collections.<ItemStack>emptyList());
        assertTrue(arch.initialize());
        return arch;
    }

    private static void bootArchToLinux(RiscVArchitecture arch) {
        ExecutionResult res = arch.runThreaded(false);
        for (int step = 0; step < 12 && !arch.isLinuxMode(); step++) {
            if (res instanceof ExecutionResult.SynchronizedCall) {
                arch.runSynchronized();
                res = arch.runThreaded(true);
            } else if (res instanceof ExecutionResult.Error) {
                throw new AssertionError("Boot failed with error: " + ((ExecutionResult.Error) res).message);
            } else {
                res = arch.runThreaded(false);
            }
        }
        assertTrue("Expected RiscVArchitecture to enter Linux mode (last result=" + res + ")", arch.isLinuxMode());
    }

    private static TileEntityScreenT4 createPhysicalScreenT4(World world, int x, int y, int z, int w, int h) {
        TileEntityScreenT4 te = new TileEntityScreenT4();
        te.setWorldObj(world);
        te.xCoord = x;
        te.yCoord = y;
        te.zCoord = z;
        te.getBuffer()
            .setResolution(w, h);
        return te;
    }

    private static TileEntityScreenT4 createSingleplayerPhysicalScreenT4(World world, int x, int y, int z, int w,
        int h) {
        TileEntityScreenT4 te = new TileEntityScreenT4() {

            @Override
            protected boolean isIntegratedServerSingleplayer() {
                return true;
            }
        };
        te.setWorldObj(world);
        te.xCoord = x;
        te.yCoord = y;
        te.zCoord = z;
        te.getBuffer()
            .setResolution(w, h);
        return te;
    }

    private static SmartTerminalServer createSmartTerminalServer(MockRackHolder rackHolder, int slot,
        String screenAddr, String kbdAddr) {
        Component mockScreenNode = createMockComponent(screenAddr, SmartTerminalServer.COMPONENT_NAME, null);
        Component mockKbdNode = createMockComponent(kbdAddr, SmartTerminalServer.KEYBOARD_COMPONENT_NAME, null);
        SmartTerminalServer server = new SmartTerminalServer(rackHolder.rack, slot, mockScreenNode, mockKbdNode);
        rackHolder.mountables[slot] = server;
        server.onLifecycleStateChange(Lifecycle.LifecycleState.Initialized);
        return server;
    }

    private static Component createMockComponent(final String addr, final String type, final Object host) {
        return (Component) Proxy.newProxyInstance(
            Component.class.getClassLoader(),
            new Class<?>[] { Component.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    String n = method.getName();
                    if ("address".equals(n)) {
                        return addr;
                    }
                    if ("name".equals(n)) {
                        return type;
                    }
                    if ("host".equals(n)) {
                        return host;
                    }
                    if ("canBeSeenFrom".equals(n)) {
                        return Boolean.TRUE;
                    }
                    return defaultReturn(method.getReturnType());
                }
            });
    }

    private static final class CoexistenceMachineEnv {

        final Map<String, String> components = new LinkedHashMap<String, String>();
        final Map<String, Component> byAddr = new HashMap<String, Component>();
        final Deque<Signal> signals = new ArrayDeque<Signal>();
        final Machine machine;

        String classicGpuAddr;
        int classicGpuWidth = 80;
        int classicGpuHeight = 25;
        String classicGpuBoundScreen;
        final AtomicInteger classicGpuSetCalls = new AtomicInteger();
        final StringBuilder classicGpuTextLog = new StringBuilder();
        long worldTime = 100L;

        CoexistenceMachineEnv(final byte[] kernelImage) {
            final String eepromAddr = "eeprom-coex";
            final String fsAddr = "fs-coex";
            components.put(eepromAddr, "eeprom");
            components.put(fsAddr, "filesystem");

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
                            return "machine-coex-" + System.identityHashCode(CoexistenceMachineEnv.this);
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
                            worldTime += 2L;
                            return Long.valueOf(worldTime);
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
                            if (classicGpuAddr != null && classicGpuAddr.equals(addr)) {
                                if ("getScreen".equals(fn)) {
                                    return new Object[] { classicGpuBoundScreen };
                                }
                                if ("bind".equals(fn) && fnArgs.length >= 1) {
                                    classicGpuBoundScreen = String.valueOf(fnArgs[0]);
                                    return new Object[] { Boolean.TRUE };
                                }
                                if ("getResolution".equals(fn) || "getViewport".equals(fn)) {
                                    if (classicGpuBoundScreen == null) {
                                        return new Object[] { null, "no screen" };
                                    }
                                    return new Object[] { Integer.valueOf(classicGpuWidth),
                                        Integer.valueOf(classicGpuHeight) };
                                }
                                if ("set".equals(fn) && fnArgs.length >= 3) {
                                    classicGpuSetCalls.incrementAndGet();
                                    classicGpuTextLog.append(String.valueOf(fnArgs[2]));
                                    return new Object[] { Boolean.TRUE };
                                }
                                if ("copy".equals(fn) || "setForeground".equals(fn)
                                    || "setBackground".equals(fn)
                                    || "setActiveBuffer".equals(fn)) {
                                    return new Object[] { Boolean.TRUE };
                                }
                            }
                        }
                        return defaultReturn(method.getReturnType());
                    }
                });
        }

        void addComponent(String addr, String type, Object host) {
            components.put(addr, type);
            byAddr.put(addr, createMockComponent(addr, type, host));
        }

        void removeComponent(String addr) {
            components.remove(addr);
            byAddr.remove(addr);
        }

        void enableClassicGpu(String gpuAddr, int cols, int rows) {
            this.classicGpuAddr = gpuAddr;
            this.classicGpuWidth = cols;
            this.classicGpuHeight = rows;
            components.put(gpuAddr, "gpu");
            byAddr.put(gpuAddr, createMockComponent(gpuAddr, "gpu", null));
        }
    }

    private static final class MockRackHolder {

        final RackMountable[] mountables = new RackMountable[4];
        final Rack rack;

        MockRackHolder(final World world, final int x, final int y, final int z) {
            this.rack = (Rack) Proxy.newProxyInstance(
                Rack.class.getClassLoader(),
                new Class<?>[] { Rack.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String m = method.getName();
                        if ("world".equals(m)) {
                            return world;
                        }
                        if ("xPosition".equals(m)) {
                            return Double.valueOf(x + 0.5D);
                        }
                        if ("yPosition".equals(m)) {
                            return Double.valueOf(y + 0.5D);
                        }
                        if ("zPosition".equals(m)) {
                            return Double.valueOf(z + 0.5D);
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

    private static byte[] buildMinimalRv64SpinKernel() {
        byte[] img = new byte[4096];
        img[0] = 0x73; // wfi
        img[1] = 0x00;
        img[2] = 0x50;
        img[3] = 0x10;
        img[4] = 0x6F; // jal x0, -4
        img[5] = (byte) 0xF0;
        img[6] = (byte) 0xDF;
        img[7] = (byte) 0xFF;
        img[10] = 0x20; // text_offset = 0x200000
        img[17] = 0x10; // image_size = 4096
        img[48] = 'R';
        img[49] = 'I';
        img[50] = 'S';
        img[51] = 'C';
        img[52] = 'V';
        return img;
    }

    private static final class StubWorld extends World {

        StubWorld() {
            super(null, null, (WorldProvider) null, (WorldSettings) null, null);
        }

        @Override
        public boolean blockExists(int x, int y, int z) {
            return false;
        }

        @Override
        public TileEntity getTileEntity(int x, int y, int z) {
            return null;
        }

        @Override
        public int getBlockMetadata(int x, int y, int z) {
            return 0;
        }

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

    private static final class StubClassicScreenTileEntity extends TileEntity {}

    private static TileEntity createStubTileEntity(World world) throws Exception {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field theUnsafe = unsafeClass.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        Object unsafe = theUnsafe.get(null);
        TileEntity te = (TileEntity) unsafeClass.getMethod("allocateInstance", Class.class)
            .invoke(unsafe, StubClassicScreenTileEntity.class);
        te.setWorldObj(world);
        return te;
    }

    private static RackMountable createStubRackMountable() {
        return new RackMountable() {

            @Override
            public NBTTagCompound getData() {
                return new NBTTagCompound();
            }

            @Override
            public int getConnectableCount() {
                return 0;
            }

            @Override
            public RackBusConnectable getConnectableAt(int index) {
                return null;
            }

            @Override
            public boolean onActivate(EntityPlayer player, float hitX, float hitY) {
                return false;
            }

            @Override
            public EnumSet<StateAware.State> getCurrentState() {
                return EnumSet.noneOf(StateAware.State.class);
            }

            @Override
            public Node node() {
                return null;
            }

            @Override
            public void onConnect(Node node) {}

            @Override
            public void onDisconnect(Node node) {}

            @Override
            public void onMessage(Message message) {}

            @Override
            public boolean canUpdate() {
                return false;
            }

            @Override
            public void update() {}

            @Override
            public void load(NBTTagCompound nbt) {}

            @Override
            public void save(NBTTagCompound nbt) {}
        };
    }

    private static World createHeadlessWorld(boolean isRemote, int dimId) throws Exception {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field theUnsafe = unsafeClass.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        Object unsafe = theUnsafe.get(null);
        StubWorld world = (StubWorld) unsafeClass.getMethod("allocateInstance", Class.class)
            .invoke(unsafe, StubWorld.class);
        world.isRemote = isRemote;
        WorldProvider provider = new WorldProvider() {

            @Override
            public String getDimensionName() {
                return "CoexistenceTestDim";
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
