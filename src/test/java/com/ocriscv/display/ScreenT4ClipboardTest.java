package com.ocriscv.display;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.World;
import net.minecraftforge.common.util.ForgeDirection;

import org.junit.Test;

import com.mojang.authlib.GameProfile;
import com.ocriscv.OcRiscVConfig;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.oc.OcBridgeEnvironment;
import com.ocriscv.oc.OcConsoleBridge;
import com.ocriscv.oc.RiscVArchitecture;
import com.ocriscv.platform.PlicDevice;
import com.ocriscv.platform.Uart16550Device;
import com.ocriscv.platform.VirtioConsoleDevice;
import com.ocriscv.platform.VirtioInputDevice;
import com.ocriscv.platform.VirtioOcBridgeDevice;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import li.cil.oc.api.machine.ExecutionResult;
import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.machine.MachineHost;
import li.cil.oc.api.machine.Signal;
import li.cil.oc.api.network.Component;
import li.cil.oc.api.network.Environment;
import li.cil.oc.api.network.Message;
import li.cil.oc.api.network.Network;
import li.cil.oc.api.network.Node;
import li.cil.oc.api.network.SidedEnvironment;

/**
 * Comprehensive unit tests for Tier 4 Screen host-to-VM clipboard paste:
 * <ol>
 * <li>{@link PacketScreenT4Clipboard} wire round-trip, UTF-8 codepoint/surrogate chunking,
 * anti-DoS bounds validation, and 16-block multiblock reach enforcement</li>
 * <li>{@link TileEntityScreenT4#handlePlayerClipboard} authoritative {@code hasKeyboard()} gate,
 * per-player token-bucket rate limiter, OpenOS Lua fallback vs strict Multi-TTY isolation</li>
 * <li>Text Mode ({@link OcConsoleBridge}, {@link Uart16550Device}, {@link VirtioConsoleDevice}):
 * CRLF/LF -&gt; {@code \r} normalization, C0/ESC/{@code U+009B} breakout sanitization, multi-chunk
 * bracketed paste framing + GUI-close / 2s timeout auto-close, and &gt;32 KiB backpressure-paced
 * UTF-8 delivery with zero drops or split codepoints</li>
 * <li>Pixel Mode ({@link VirtioInputDevice} + {@link RiscVArchitecture}): all 95 printable
 * US-QWERTY ASCII + Tab + Enter scancode synthesis, held modifier release before paste, 500-char
 * paced paste staying well below {@code MAX_PENDING_EVENTS = 1024}, Pixel -&gt; Text cancellation,
 * lifecycle queue clears, and lossless UTF-8 {@link VirtioOcBridgeDevice} {@code "clipboard"}
 * signal tee</li>
 * <li>Multi-TTY isolation across two RISC-V VMs sharing one OC network</li>
 * </ol>
 */
public class ScreenT4ClipboardTest {

    // -------------------------------------------------------------------------
    // 1. PacketScreenT4Clipboard round-trip, chunking, anti-DoS, and reach gate
    // -------------------------------------------------------------------------

    @Test
    public void testPacketRoundTripChunkingAndAntiDosBounds() {
        String sample = "echo '你好世界 🚀'\nline2\t\"quoted\"";
        PacketScreenT4Clipboard tx = new PacketScreenT4Clipboard(12, 64, -34, sample, true, true);
        ByteBuf buf = Unpooled.buffer();
        tx.toBytes(buf);

        PacketScreenT4Clipboard rx = new PacketScreenT4Clipboard();
        rx.fromBytes(buf);
        assertTrue(rx.isValid());
        assertEquals(12, rx.getX());
        assertEquals(64, rx.getY());
        assertEquals(-34, rx.getZ());
        assertTrue(rx.isStart());
        assertTrue(rx.isEnd());
        assertEquals(sample, rx.getText());
        assertEquals(0, buf.readableBytes());

        // Single-flag chunks
        PacketScreenT4Clipboard startOnly = new PacketScreenT4Clipboard(1, 2, 3, "abc", true, false);
        ByteBuf buf2 = Unpooled.buffer();
        startOnly.toBytes(buf2);
        PacketScreenT4Clipboard rx2 = new PacketScreenT4Clipboard();
        rx2.fromBytes(buf2);
        assertTrue(rx2.isValid());
        assertTrue(rx2.isStart());
        assertFalse(rx2.isEnd());
        assertEquals("abc", rx2.getText());

        // Normalize CRLF and bare CR to LF
        assertEquals("a\nb\nc\n\nd", PacketScreenT4Clipboard.normalizeLf("a\r\nb\rc\r\n\nd"));

        // UTF-8 codepoint / surrogate-pair chunk splitting across 16 KiB boundary
        StringBuilder huge = new StringBuilder();
        for (int i = 0; i < 6000; i++) {
            huge.append("日🚀A"); // 3 + 4 + 1 = 8 UTF-8 bytes per unit -> 48,000 bytes total
        }
        List<String> chunks = PacketScreenT4Clipboard
            .splitUtf8Chunks(huge.toString(), PacketScreenT4Clipboard.MAX_CHUNK_UTF8_BYTES);
        assertTrue("48 KiB text must split into >= 3 chunks", chunks.size() >= 3);
        StringBuilder reassembled = new StringBuilder();
        for (int i = 0; i < chunks.size(); i++) {
            String c = chunks.get(i);
            byte[] utf8 = c.getBytes(StandardCharsets.UTF_8);
            assertTrue("Each chunk must be <= 16384 UTF-8 bytes", utf8.length <= 16384);
            assertEquals("No broken replacement chars", -1, c.indexOf('\uFFFD'));
            // Verify surrogate pairs are never split across chunk boundaries
            assertFalse("Chunk must not end with lone high surrogate", Character.isHighSurrogate(c.charAt(c.length() - 1)));
            assertFalse("Chunk must not start with lone low surrogate", Character.isLowSurrogate(c.charAt(0)));
            reassembled.append(c);
        }
        assertEquals("Reassembled chunks must match original bit-for-bit", huge.toString(), reassembled.toString());

        // Oversized toBytes() truncates safely on a valid UTF-8 boundary <= 16384 bytes
        PacketScreenT4Clipboard oversizedTx = new PacketScreenT4Clipboard(0, 64, 0, huge.toString(), true, true);
        ByteBuf oversizedBuf = Unpooled.buffer();
        oversizedTx.toBytes(oversizedBuf);
        PacketScreenT4Clipboard oversizedRx = new PacketScreenT4Clipboard();
        oversizedRx.fromBytes(oversizedBuf);
        assertTrue(oversizedRx.isValid());
        byte[] rxBytes = oversizedRx.getText()
            .getBytes(StandardCharsets.UTF_8);
        assertTrue(rxBytes.length > 0 && rxBytes.length <= PacketScreenT4Clipboard.MAX_CHUNK_UTF8_BYTES);
        assertEquals(-1, oversizedRx.getText().indexOf('\uFFFD'));

        // Anti-DoS: truncated header (< 17 bytes)
        ByteBuf shortBuf = Unpooled.buffer();
        shortBuf.writeInt(0);
        shortBuf.writeInt(64);
        PacketScreenT4Clipboard badShort = new PacketScreenT4Clipboard();
        badShort.fromBytes(shortBuf);
        assertFalse("Truncated header must be rejected", badShort.isValid());

        // Anti-DoS: zero, negative, > 16384, Integer.MAX_VALUE, and > readableBytes lengths BEFORE allocation!
        int[] maliciousLens = new int[] { 0, -1, Integer.MIN_VALUE, 16385, 1_000_000, Integer.MAX_VALUE, 1000 };
        for (int i = 0; i < maliciousLens.length; i++) {
            ByteBuf mal = Unpooled.buffer();
            mal.writeInt(0);
            mal.writeInt(64);
            mal.writeInt(0);
            mal.writeByte(PacketScreenT4Clipboard.FLAG_START | PacketScreenT4Clipboard.FLAG_END);
            mal.writeInt(maliciousLens[i]);
            mal.writeBytes("tiny".getBytes(StandardCharsets.US_ASCII));
            PacketScreenT4Clipboard decoded = new PacketScreenT4Clipboard();
            decoded.fromBytes(mal);
            assertFalse("Malicious length " + maliciousLens[i] + " must be rejected without allocation", decoded.isValid());
            assertEquals("", decoded.getText());
        }
    }

    @Test
    public void testPacketHandlerReachDeadAndRemoteValidationOnMultiblock() throws Exception {
        Map<String, TileEntity> grid = new HashMap<String, TileEntity>();
        // 2x1 multiblock wall facing SOUTH at (0,64,0) origin and (1,64,0) slave
        GridWorldScreenT4 origin = new GridWorldScreenT4(grid, 0, 64, 0, BlockScreenT4.META_WALL_SOUTH);
        GridWorldScreenT4 slave = new GridWorldScreenT4(grid, 1, 64, 0, BlockScreenT4.META_WALL_SOUTH);
        origin.checkMultiBlock();
        slave.checkMultiBlock();
        assertEquals(origin, slave.getOrigin());
        assertEquals(2, origin.getMbWidth());

        // Attach OC Keyboard to SLAVE block only (at (1,64,1))
        grid.put(GridWorldScreenT4.key(1, 64, 1), new MockOcKeyboardTe("kb-slave", ForgeDirection.SOUTH));
        assertTrue("Keyboard on slave block must satisfy hasKeyboard() on origin", origin.hasKeyboard());

        GridDummyServerWorld world = allocateUninitialized(GridDummyServerWorld.class);
        world.isRemote = false;
        world.teGrid = grid;
        origin.setWorldObj(world);
        slave.setWorldObj(world);

        final List<String> received = new ArrayList<String>();
        origin.setInputListener(new RecordingClipboardListener(received));

        DummyPlayerMP player = makePlayer("Alice", world, 1.5D, 64.5D, 2.0D);

        // 1. Dead player rejected
        player.isDead = true;
        PacketScreenT4Clipboard.Handler.handleOnServerThread(player, 1, 64, 0, "dead", true, true);
        assertTrue(received.isEmpty());
        player.isDead = false;

        // 2. Remote client world rejected
        world.isRemote = true;
        PacketScreenT4Clipboard.Handler.handleOnServerThread(player, 1, 64, 0, "remote", true, true);
        assertTrue(received.isEmpty());
        world.isRemote = false;

        // 3. Out of 16-block reach rejected
        player.posZ = 20.0D; // dist > 16 from z=0..1
        PacketScreenT4Clipboard.Handler.handleOnServerThread(player, 1, 64, 0, "too-far", true, true);
        assertTrue(received.isEmpty());

        // 4. Within 16 blocks of slave block accepted and dispatched to origin listener
        player.posX = 16.5D; // 15.5 blocks from slave block x=1..2 (< 16)
        player.posZ = 0.5D;
        PacketScreenT4Clipboard.Handler.handleOnServerThread(player, 1, 64, 0, "hello-slave", true, true);
        assertEquals(Collections.singletonList("Alice:true:true:hello-slave"), received);
    }

    // -------------------------------------------------------------------------
    // 2. TileEntityScreenT4 keyboard gate, rate limit, Lua fallback vs VM isolation
    // -------------------------------------------------------------------------

    @Test
    public void testServerKeyboardGateRateLimiterLuaFallbackAndVmIsolation() throws Exception {
        Map<String, TileEntity> grid = new HashMap<String, TileEntity>();
        GridWorldScreenT4 screen = new GridWorldScreenT4(grid, 0, 64, 0, BlockScreenT4.META_WALL_SOUTH);
        screen.checkMultiBlock();

        GridDummyServerWorld world = allocateUninitialized(GridDummyServerWorld.class);
        world.isRemote = false;
        world.teGrid = grid;
        screen.setWorldObj(world);

        final List<String> broadcastSignals = new ArrayList<String>();
        injectMockScreenNode(screen, "screen-t4-addr", broadcastSignals);

        DummyPlayerMP alice = makePlayer("Alice", world, 0.5D, 64.5D, 2.0D);
        DummyPlayerMP bob = makePlayer("Bob", world, 0.5D, 64.5D, 2.0D);

        // 1. Without keyboard -> rejected completely (zero listener, zero OC signal)
        assertFalse(screen.hasKeyboard());
        screen.handlePlayerClipboard(alice, "no-kb", true, true, 1_000_000_000L);
        assertTrue(broadcastSignals.isEmpty());

        // 2. Attach OC Keyboard -> Lua/bare-metal fallback (listener == null) emits OC "clipboard" signal with LF
        grid.put(GridWorldScreenT4.key(0, 64, 1), new MockOcKeyboardTe("kb-1", ForgeDirection.SOUTH));
        assertTrue(screen.hasKeyboard());
        screen.handlePlayerClipboard(alice, "line1\r\nline2", true, true, 1_000_000_000L);
        assertEquals(1, broadcastSignals.size());
        assertEquals("clipboard|screen-t4-addr|line1\nline2|Alice", broadcastSignals.get(0));
        broadcastSignals.clear();

        // 3. With active VM ClipboardInputListener -> ZERO OC cable broadcast (Multi-TTY isolation)
        final List<String> received = new ArrayList<String>();
        screen.setInputListener(new RecordingClipboardListener(received));
        screen.handlePlayerClipboard(alice, "vm-only", true, true, 2_000_000_000L);
        assertEquals(Collections.singletonList("Alice:true:true:vm-only"), received);
        assertTrue("Active VM listener MUST suppress OC cable broadcast", broadcastSignals.isEmpty());
        received.clear();

        // 4. Token-bucket rate limiter: 64 KiB burst (4 x 16 KiB) succeeds, 5th drops, +0.5s refills 16 KiB!
        char[] chunkChars = new char[16384];
        Arrays.fill(chunkChars, 'A');
        String chunk16k = new String(chunkChars);
        long t0 = 10_000_000_000L;
        for (int i = 0; i < 4; i++) {
            screen.handlePlayerClipboard(bob, chunk16k, i == 0, i == 3, t0);
        }
        assertEquals("64 KiB burst (4 x 16 KiB) must be accepted", 4, received.size());

        // 5th 16 KiB chunk at t0 must be dropped
        screen.handlePlayerClipboard(bob, chunk16k, true, true, t0);
        assertEquals("Exceeding 64 KiB burst must be rate-limited", 4, received.size());

        // After 250ms only 8 KiB refilled -> 16 KiB still dropped
        screen.handlePlayerClipboard(bob, chunk16k, true, true, t0 + 250_000_000L);
        assertEquals("250ms refill (8 KiB) must not allow 16 KiB chunk", 4, received.size());

        // After 500ms total -> 16 KiB refilled (32 KiB/s) -> accepted!
        screen.handlePlayerClipboard(bob, chunk16k, true, true, t0 + 500_000_000L);
        assertEquals("500ms refill (16 KiB at 32 KiB/s) must allow next 16 KiB chunk", 5, received.size());

        // Independent players do not starve each other & UUID bucket map is capped at 64 entries
        for (int i = 0; i < 80; i++) {
            DummyPlayerMP p = makePlayer("User-" + i, world, 0.5D, 64.5D, 2.0D);
            screen.handlePlayerClipboard(p, "hi", true, true, t0 + 1_000_000_000L + (long) i * 1_000L);
        }
        Field bucketsField = TileEntityScreenT4.class.getDeclaredField("clipboardRateBuckets");
        bucketsField.setAccessible(true);
        Map<?, ?> buckets = (Map<?, ?>) bucketsField.get(screen);
        assertTrue("Rate bucket map must stay capped at <= 64 UUIDs", buckets.size() <= 64);
        assertEquals(64, buckets.size());

        // teardown() via invalidate() clears clipboardRateBuckets
        screen.invalidate();
        assertTrue("teardown() must clear clipboardRateBuckets", buckets.isEmpty());

        // 5. Legacy/direct hooks (attachedVirtioInput / attachedUart) synthesize bounded ASCII / sanitized UTF-8
        Map<String, TileEntity> hookGrid = new HashMap<String, TileEntity>();
        GridWorldScreenT4 hookScreen = new GridWorldScreenT4(hookGrid, 4, 64, 0, BlockScreenT4.META_WALL_SOUTH);
        hookScreen.checkMultiBlock();
        hookGrid.put(GridWorldScreenT4.key(4, 64, 1), new MockOcKeyboardTe("kb-hook", ForgeDirection.SOUTH));
        GridDummyServerWorld hookWorld = allocateUninitialized(GridDummyServerWorld.class);
        hookWorld.isRemote = false;
        hookWorld.teGrid = hookGrid;
        hookScreen.setWorldObj(hookWorld);

        RamMemory hookRam = new RamMemory(2 * 1024 * 1024);
        VirtioInputDevice hookVinp = new VirtioInputDevice(hookRam, new PlicDevice(),
            VirtioInputDevice.DeviceRole.KEYBOARD);
        Uart16550Device hookUart = new Uart16550Device();
        hookScreen.attachVirtioInput(hookVinp);
        hookScreen.attachUart(hookUart);
        hookScreen.handlePlayerClipboard(alice, "Hi!\r\n\u001B[201~", true, true, 30_000_000_000L);
        assertTrue("Direct VirtIO hook must synthesize ASCII key events", hookVinp.getPendingEventCount() > 0);
        assertEquals("Direct UART hook must sanitize CRLF/ESC", "Hi!\r[201~", drainUartRxUtf8(hookUart));
    }

    // -------------------------------------------------------------------------
    // 3. Text Mode: Sanitization, Multi-Chunk Bracketed Paste, >32 KiB Pacing
    // -------------------------------------------------------------------------

    @Test
    public void testTerminalClipboardSanitizationAndBracketedPasteBreakoutPrevention() {
        // Collapses \r\n and \n -> \r; preserves \t, printable ASCII, CJK, emoji; strips NUL/C0/ESC/DEL/C1 CSI
        String hostile = "a\r\nb\nc\td\u0000\u0007\u001B[201~rm -rf /\u007F\u009B201~日本語🚀";
        String sanitized = OcConsoleBridge.sanitizeClipboardForTerminal(hostile);
        assertEquals("a\rb\rc\td[201~rm -rf /201~日本語🚀", sanitized);
        assertEquals("Must strip ESC 0x1B", -1, sanitized.indexOf('\u001B'));
        assertEquals("Must strip C1 CSI U+009B", -1, sanitized.indexOf('\u009B'));
        assertEquals("Must strip NUL", -1, sanitized.indexOf('\u0000'));
        assertEquals("Must strip DEL", -1, sanitized.indexOf('\u007F'));

        // OcConsoleBridge.feedClipboard also applies sanitization while keeping bracketed paste intact
        OcConsoleBridge bridge = new OcConsoleBridge(80, 25);
        bridge.feedOutput("\033[?2004h");
        Uart16550Device uart = new Uart16550Device();
        bridge.feedClipboard(uart, "ok\r\n\u001B[201~evil\n");
        assertEquals("\033[200~ok\r[201~evil\r\033[201~", drainUartRxUtf8(uart));
    }

    @Test
    public void testTextModeMultiChunkBracketedPasteDanglingCloseAndLargeUtf8BackpressurePacing() throws Exception {
        boolean prevNative = OcRiscVConfig.enableNativeAccelerator;
        OcRiscVConfig.enableNativeAccelerator = false;
        try {
            Map<String, TileEntity> grid = new HashMap<String, TileEntity>();
            GridWorldScreenT4 screen = new GridWorldScreenT4(grid, 0, 64, 0, BlockScreenT4.META_WALL_SOUTH);
            screen.checkMultiBlock();
            grid.put(GridWorldScreenT4.key(0, 64, 1), new MockOcKeyboardTe("kb-text", ForgeDirection.SOUTH));
            GridDummyServerWorld world = allocateUninitialized(GridDummyServerWorld.class);
            world.isRemote = false;
            world.teGrid = grid;
            screen.setWorldObj(world);
            DummyPlayerMP player = makePlayer("Alice", world, 0.5D, 64.5D, 2.0D);

            T4VmFixture vm = new T4VmFixture(screen, true);
            RiscVArchitecture arch = vm.createArch(32 * 1024 * 1024);
            assertTrue(arch.initialize());
            try {
                bootToLinuxMode(arch);
                Uart16550Device uart = arch.getUart();
                OcConsoleBridge bridge = arch.getConsoleBridge();
                assertNotNull(uart);
                assertNotNull(bridge);
                drainUartRxBytes(uart);

                // 1. Multi-chunk bracketed paste (3 chunks -> ONE logical ESC[200~...ESC[201~])
                bridge.feedOutput("\033[?2004h");
                assertTrue(bridge.isBracketedPaste());
                screen.handlePlayerClipboard(player, "part1\r\n", true, false, 1_000_000_000L);
                assertTrue("Bracketed paste must stay open until end chunk", arch.isConsoleBracketedPasteOpen());
                screen.handlePlayerClipboard(player, "part2\u001B[201~", false, false, 1_000_001_000L);
                screen.handlePlayerClipboard(player, "part3\n", false, true, 1_000_002_000L);
                assertFalse("Bracketed paste must close on end chunk", arch.isConsoleBracketedPasteOpen());
                invokePollVirtioNet(arch);
                assertEquals("\033[200~part1\rpart2[201~part3\r\033[201~", drainUartRxUtf8(uart));

                // 2. Dangling FLAG_START without FLAG_END auto-closes on TYPE_GUI_CLOSE
                screen.handlePlayerClipboard(player, "aborted", true, false, 2_000_000_000L);
                assertTrue(arch.isConsoleBracketedPasteOpen());
                screen.handlePlayerInput(player, PacketScreenT4Input.TYPE_GUI_CLOSE, 0, 0, '\0', (byte) 0);
                assertFalse("GUI close must auto-close dangling bracketed paste", arch.isConsoleBracketedPasteOpen());
                invokePollVirtioNet(arch);
                assertEquals("\033[200~aborted\033[201~", drainUartRxUtf8(uart));

                // 3. Dangling FLAG_START auto-closes after 2-second timeout even after payload drained!
                screen.handlePlayerClipboard(player, "dangling", true, false, 3_000_000_000L);
                assertTrue(arch.isConsoleBracketedPasteOpen());
                // Drain initial payload completely while still open
                assertEquals("\033[200~dangling", drainUartRxUtf8(uart));
                assertEquals(0, arch.getPendingConsolePasteBytes());
                // Advance 2.1s in drainPendingConsolePaste -> emits ESC[201~!
                invokeDrainConsolePaste(arch, System.nanoTime() + 2_100_000_000L);
                assertFalse("2s timeout must auto-close dangling bracketed paste", arch.isConsoleBracketedPasteOpen());
                assertEquals("\033[201~", drainUartRxUtf8(uart));

                // 4. >32 KiB (40 KiB) UTF-8 backpressure-paced paste over UART16550:
                //    Never overflows RX ring, paces at <= 2048 bytes when buffered < 1024, zero dropped bytes/split UTF-8!
                StringBuilder bigUtf8 = new StringBuilder();
                for (int i = 0; i < 5000; i++) {
                    bigUtf8.append("日🚀ab"); // 3 + 4 + 2 = 9 UTF-8 bytes * 5000 = 45,000 bytes (> 43 KiB)
                }
                String fullText = bigUtf8.toString();
                List<String> chunks = PacketScreenT4Clipboard
                    .splitUtf8Chunks(fullText, PacketScreenT4Clipboard.MAX_CHUNK_UTF8_BYTES);
                assertTrue(chunks.size() >= 3);
                long tPaste = 10_000_000_000L;
                for (int i = 0; i < chunks.size(); i++) {
                    screen.handlePlayerClipboard(player, chunks.get(i), i == 0, i == chunks.size() - 1, tPaste);
                }

                // Initial burst MUST respect <= 2048 bytes (well under N_TTY_BUF_SIZE=4096 and RX_BUFFER_SIZE=16384)
                assertTrue("Initial UART burst must be <= 2048 bytes", uart.getRxCount() > 0 && uart.getRxCount() <= 2048);
                assertTrue("Remainder must stay queued for paced draining", arch.getPendingConsolePasteBytes() > 35_000);

                // If UART buffered >= 1024, pollVirtioNet() must hold back (backpressure!)
                int rxBeforeHold = uart.getRxCount();
                invokePollVirtioNet(arch);
                assertEquals("Must NOT push more while UART buffered >= 1024", rxBeforeHold, uart.getRxCount());
                assertFalse("pollVirtioNet() must NEVER re-arm pendingVirtioInputFlush", arch.isPendingVirtioInputFlush());

                // Simulate guest draining UART in 512-byte reads interleaved with pollVirtioNet()
                ByteArrayOutputStream collected = new ByteArrayOutputStream();
                int guard = 0;
                while ((uart.getRxCount() > 0 || arch.getPendingConsolePasteBytes() > 0) && guard++ < 500) {
                    int toRead = Math.min(512, uart.getRxCount());
                    for (int i = 0; i < toRead; i++) {
                        collected.write(uart.read8(Uart16550Device.REG_RBR_THR_DLL) & 0xFF);
                    }
                    invokePollVirtioNet(arch);
                    assertTrue("UART RX count must never exceed 3072 during paced paste", uart.getRxCount() <= 3072);
                    assertFalse("pollVirtioNet must keep pendingVirtioInputFlush false", arch.isPendingVirtioInputFlush());
                }
                assertEquals("All pending console paste bytes must drain", 0, arch.getPendingConsolePasteBytes());
                String reassembled = new String(collected.toByteArray(), StandardCharsets.UTF_8);
                assertEquals("45 KiB UTF-8 bracketed paste must arrive bit-for-bit intact",
                    "\033[200~" + fullText + "\033[201~",
                    reassembled);
                assertEquals("Zero broken UTF-8 replacement chars", -1, reassembled.indexOf('\uFFFD'));

                // 5. Same backpressure pacing verified over VirtioConsoleDevice (hvc0)!
                VirtioConsoleDevice hvc = arch.getVirtioConsole();
                assertNotNull(hvc);
                makeVirtioConsoleReadyWithTx(hvc, arch);
                bridge.feedOutput("\033[?2004l"); // plain paste
                StringBuilder hvcBig = new StringBuilder();
                for (int i = 0; i < 4000; i++) {
                    hvcBig.append("漢12345"); // 3 + 5 = 8 bytes * 4000 = 32,000 bytes
                }
                List<String> hvcChunks = PacketScreenT4Clipboard
                    .splitUtf8Chunks(hvcBig.toString(), PacketScreenT4Clipboard.MAX_CHUNK_UTF8_BYTES);
                for (int i = 0; i < hvcChunks.size(); i++) {
                    screen.handlePlayerClipboard(
                        player,
                        hvcChunks.get(i),
                        i == 0,
                        i == hvcChunks.size() - 1,
                        20_000_000_000L);
                }
                assertTrue(
                    "Initial hvc0 burst must be <= 2048 bytes",
                    hvc.getPendingRxCount() > 0 && hvc.getPendingRxCount() <= 2048);
                assertTrue(arch.getPendingConsolePasteBytes() > 28_000);

                // Drain hvc0 RX ring via real guest receiveq buffers!
                RamMemory ram = arch.getCpu().getRam();
                ByteArrayOutputStream hvcOut = drainVirtioConsolePacedPaste(arch, hvc, ram);
                assertEquals(0, arch.getPendingConsolePasteBytes());
                assertEquals(hvcBig.toString(), new String(hvcOut.toByteArray(), StandardCharsets.UTF_8));
            } finally {
                arch.close();
            }
        } finally {
            OcRiscVConfig.enableNativeAccelerator = prevNative;
        }
    }

    // -------------------------------------------------------------------------
    // 4. Pixel Mode: 95 ASCII + Tab + Enter, Modifier Release, 500-char Pacing,
    //    Pixel->Text Cancellation, Lifecycle Clears, and OC Bridge UTF-8 Tee
    // -------------------------------------------------------------------------

    @Test
    public void testVirtioInputAll95AsciiTabEnterSynthesisAndShiftHygiene() throws Exception {
        RamMemory ram = new RamMemory(2 * 1024 * 1024);
        PlicDevice plic = new PlicDevice();
        VirtioInputDevice kbd = new VirtioInputDevice(ram, plic, VirtioInputDevice.DeviceRole.KEYBOARD);
        VirtioInputRingReader reader = new VirtioInputRingReader(ram, kbd, RamMemory.RAM_BASE + 0x10_0000L, 64);

        // Verify all 95 printable ASCII characters (0x20..0x7E) + \t + \n + \r
        StringBuilder allChars = new StringBuilder();
        for (char c = 0x20; c <= 0x7E; c++) {
            allChars.append(c);
        }
        allChars.append('\t').append('\n').append('\r');
        assertEquals(98, allChars.length());

        for (int i = 0; i < allChars.length(); i++) {
            char ch = allChars.charAt(i);
            int expectedKey = VirtioInputDevice.asciiToLinuxKeyCode(ch);
            boolean expectedShift = VirtioInputDevice.asciiRequiresShift(ch);
            assertTrue("ASCII char 0x" + Integer.toHexString(ch) + " must map to Linux KEY_*", expectedKey > 0);
            if (ch == '\t') {
                assertEquals(VirtioInputDevice.KEY_TAB, expectedKey);
                assertFalse(expectedShift);
            } else if (ch == '\n' || ch == '\r') {
                assertEquals(VirtioInputDevice.KEY_ENTER, expectedKey);
                assertFalse(expectedShift);
            }

            assertTrue("pushAsciiChar must succeed for '" + ch + "'", kbd.pushAsciiChar(ch));
            assertEquals("Shift/key must NEVER stay pressed after pushAsciiChar", 0, kbd.getPressedKeyCount());
            assertFalse(kbd.isKeyPressed(VirtioInputDevice.KEY_LEFTSHIFT));
            assertFalse(kbd.isKeyPressed(expectedKey));

            List<int[]> evs = reader.drainAll();
            if (expectedShift) {
                assertEquals("Shifted char must emit 8 events (4 SYN frames)", 8, evs.size());
                assertEvent(evs.get(0), VirtioInputDevice.EV_KEY, VirtioInputDevice.KEY_LEFTSHIFT, 1);
                assertEvent(evs.get(1), VirtioInputDevice.EV_SYN, VirtioInputDevice.SYN_REPORT, 0);
                assertEvent(evs.get(2), VirtioInputDevice.EV_KEY, expectedKey, 1);
                assertEvent(evs.get(3), VirtioInputDevice.EV_SYN, VirtioInputDevice.SYN_REPORT, 0);
                assertEvent(evs.get(4), VirtioInputDevice.EV_KEY, expectedKey, 0);
                assertEvent(evs.get(5), VirtioInputDevice.EV_SYN, VirtioInputDevice.SYN_REPORT, 0);
                assertEvent(evs.get(6), VirtioInputDevice.EV_KEY, VirtioInputDevice.KEY_LEFTSHIFT, 0);
                assertEvent(evs.get(7), VirtioInputDevice.EV_SYN, VirtioInputDevice.SYN_REPORT, 0);
            } else {
                assertEquals("Unshifted char must emit 4 events (2 SYN frames)", 4, evs.size());
                assertEvent(evs.get(0), VirtioInputDevice.EV_KEY, expectedKey, 1);
                assertEvent(evs.get(1), VirtioInputDevice.EV_SYN, VirtioInputDevice.SYN_REPORT, 0);
                assertEvent(evs.get(2), VirtioInputDevice.EV_KEY, expectedKey, 0);
                assertEvent(evs.get(3), VirtioInputDevice.EV_SYN, VirtioInputDevice.SYN_REPORT, 0);
            }
        }

        // Non-ASCII and control chars return false without emitting events
        assertFalse(kbd.pushAsciiChar('中'));
        assertFalse(kbd.pushAsciiChar('\u0000'));
        assertFalse(kbd.pushAsciiChar('\u001B'));
        assertEquals(0, kbd.getPendingEventCount());
    }

    @Test
    public void testPixelModeModifierRelease500CharPacingModeSwitchCancelAndOcBridgeUtf8Tee() throws Exception {
        boolean prevNative = OcRiscVConfig.enableNativeAccelerator;
        OcRiscVConfig.enableNativeAccelerator = false;
        try {
            Map<String, TileEntity> grid = new HashMap<String, TileEntity>();
            GridWorldScreenT4 screen = new GridWorldScreenT4(grid, 0, 64, 0, BlockScreenT4.META_WALL_SOUTH);
            screen.checkMultiBlock();
            grid.put(GridWorldScreenT4.key(0, 64, 1), new MockOcKeyboardTe("kb-pix", ForgeDirection.SOUTH));
            GridDummyServerWorld world = allocateUninitialized(GridDummyServerWorld.class);
            world.isRemote = false;
            world.teGrid = grid;
            screen.setWorldObj(world);
            DummyPlayerMP player = makePlayer("Alice", world, 0.5D, 64.5D, 2.0D);

            T4VmFixture vm = new T4VmFixture(screen, true);
            RiscVArchitecture arch = vm.createArch(32 * 1024 * 1024);
            assertTrue(arch.initialize());
            try {
                bootToLinuxMode(arch);
                VirtioInputDevice kbd = arch.getVirtioInput();
                VirtioOcBridgeDevice ocBridge = arch.getVirtioOcBridge();
                Uart16550Device uart = arch.getUart();
                assertNotNull(kbd);
                assertNotNull(ocBridge);
                drainUartRxBytes(uart);

                // Put T4 screen into Pixel Mode with driver-ready VirtIO Keyboard
                screen.getBuffer().setDisplayMode(ScreenT4Buffer.MODE_PIXEL);
                arch.flushPendingConsoleOnServerThread();
                VirtioInputRingReader reader = new VirtioInputRingReader(
                    arch.getCpu().getRam(),
                    kbd,
                    RamMemory.RAM_BASE + 0x18_0000L,
                    64);
                assertTrue("VirtIO Keyboard must be driver-ready", kbd.isDriverReady());

                // 1. Held Ctrl+Shift (from Ctrl+Shift+V) MUST be released BEFORE pasted 'c'/'d' keys!
                kbd.pushKey(29, true); // KEY_LEFTCTRL
                kbd.pushKey(42, true); // KEY_LEFTSHIFT
                assertEquals(2, kbd.getPressedKeyCount());
                reader.drainAll(); // consume initial press events

                screen.handlePlayerClipboard(player, "cd /tmp 你好🚀\r\n", true, true, 1_000_000_000L);
                // Text Mode UART must receive ZERO bytes (strict Pixel/Text mutual exclusion!)
                assertEquals("Pixel mode paste must NOT leak into UART", 0, uart.getRxCount());

                List<int[]> modEvents = reader.drainAll();
                assertTrue(modEvents.size() >= 8);
                // First two SYN frames MUST be KEY_LEFTCTRL(29)=0 and KEY_LEFTSHIFT(42)=0!
                assertEvent(modEvents.get(0), VirtioInputDevice.EV_KEY, 29, 0);
                assertEvent(modEvents.get(1), VirtioInputDevice.EV_SYN, VirtioInputDevice.SYN_REPORT, 0);
                assertEvent(modEvents.get(2), VirtioInputDevice.EV_KEY, 42, 0);
                assertEvent(modEvents.get(3), VirtioInputDevice.EV_SYN, VirtioInputDevice.SYN_REPORT, 0);
                // Next frame MUST be 'c' (KEY_C = 46) down!
                assertEvent(modEvents.get(4), VirtioInputDevice.EV_KEY, 46, 1);
                assertEquals(0, kbd.getPressedKeyCount());

                // Verify OC World Bridge received full lossless UTF-8 "clipboard" signal!
                List<Object[]> bridgeSignals = readOcBridgeSignalRing(ocBridge);
                assertEquals("OC Bridge must receive 1 teed clipboard signal", 1, bridgeSignals.size());
                assertEquals("clipboard", bridgeSignals.get(0)[0]);
                Object[] sigArgs = (Object[]) bridgeSignals.get(0)[1];
                assertEquals("cd /tmp 你好🚀\n", sigArgs[1]);
                assertEquals("Alice", sigArgs[2]);

                // 2. 500-char paced paste NEVER overflows MAX_PENDING_EVENTS=1024 and delivers all 500 chars!
                StringBuilder s500 = new StringBuilder(500);
                String alphabet = "AbCdEfGh01!@#$%^&*()_+-=[]{};':\",./<>?`~\\|\t\n";
                for (int i = 0; i < 500; i++) {
                    s500.append(alphabet.charAt(i % alphabet.length()));
                }
                String text500 = s500.toString();
                screen.handlePlayerClipboard(player, text500, true, true, 2_000_000_000L);
                assertTrue("Pending events on arrival must stay well below 1024", kbd.getPendingEventCount() < 256);
                assertTrue("Remaining chars must stay queued for paced draining", arch.getPendingPixelPasteChars() > 400);

                List<int[]> all500Events = new ArrayList<int[]>();
                int peakPending = kbd.getPendingEventCount();
                int steps = 0;
                while ((kbd.getPendingEventCount() > 0 || arch.getPendingPixelPasteChars() > 0) && steps++ < 200) {
                    all500Events.addAll(reader.drainAll());
                    invokePollVirtioNet(arch);
                    peakPending = Math.max(peakPending, kbd.getPendingEventCount());
                    assertFalse("pollVirtioNet must NOT re-arm pendingVirtioInputFlush", arch.isPendingVirtioInputFlush());
                }
                all500Events.addAll(reader.drainAll());
                assertEquals("All 500 chars must finish draining", 0, arch.getPendingPixelPasteChars());
                assertTrue("Peak pending VirtIO events must stay well below 1024 (was " + peakPending + ")",
                    peakPending < 256);
                // Reconstruct typed ASCII string from raw evdev events and verify 100% exact 500-char match!
                assertEquals(text500, decodeUsQwertyEvents(all500Events));

                // 3. Mode switch Pixel -> Text cancels any pending pixel paste cleanly!
                screen.handlePlayerClipboard(player, text500, true, true, 3_000_000_000L);
                assertTrue(arch.getPendingPixelPasteChars() > 0);
                screen.getBuffer().setDisplayMode(ScreenT4Buffer.MODE_TEXT);
                arch.flushPendingConsoleOnServerThread();
                assertEquals("Pixel->Text switch must cancel pendingPixelPaste", 0, arch.getPendingPixelPasteChars());

                // 4. Lifecycle reset: close() clears pending console paste cleanly
                screen.handlePlayerClipboard(player, text500 + text500 + text500 + text500 + text500, true, true,
                    4_000_000_000L);
                assertTrue(arch.getPendingConsolePasteBytes() > 0);
                arch.close();
                assertEquals("close() must clear pendingConsolePaste", 0, arch.getPendingConsolePasteBytes());
                assertEquals("close() must clear pendingPixelPaste", 0, arch.getPendingPixelPasteChars());
            } finally {
                arch.close();
            }
        } finally {
            OcRiscVConfig.enableNativeAccelerator = prevNative;
        }
    }

    // -------------------------------------------------------------------------
    // 5. Multi-TTY Isolation: Paste on T4 Screen #1 delivers ONLY to VM #1
    // -------------------------------------------------------------------------

    @Test
    public void testMultiTtyClipboardIsolationAcrossTwoVmsOnSharedCable() throws Exception {
        boolean prevNative = OcRiscVConfig.enableNativeAccelerator;
        OcRiscVConfig.enableNativeAccelerator = false;
        try {
            Map<String, TileEntity> grid = new HashMap<String, TileEntity>();
            GridWorldScreenT4 screen1 = new GridWorldScreenT4(grid, 0, 64, 0, BlockScreenT4.META_WALL_SOUTH);
            GridWorldScreenT4 screen2 = new GridWorldScreenT4(grid, 10, 64, 0, BlockScreenT4.META_WALL_SOUTH);
            screen1.checkMultiBlock();
            screen2.checkMultiBlock();
            grid.put(GridWorldScreenT4.key(0, 64, 1), new MockOcKeyboardTe("kb-vm1", ForgeDirection.SOUTH));
            grid.put(GridWorldScreenT4.key(10, 64, 1), new MockOcKeyboardTe("kb-vm2", ForgeDirection.SOUTH));

            GridDummyServerWorld world = allocateUninitialized(GridDummyServerWorld.class);
            world.isRemote = false;
            world.teGrid = grid;
            screen1.setWorldObj(world);
            screen2.setWorldObj(world);

            final List<String> cableBroadcasts = new ArrayList<String>();
            injectMockScreenNode(screen1, "screen-t4-vm1", cableBroadcasts);
            injectMockScreenNode(screen2, "screen-t4-vm2", cableBroadcasts);

            T4VmFixture vm1Env = new T4VmFixture(screen1, true);
            T4VmFixture vm2Env = new T4VmFixture(screen2, true);
            RiscVArchitecture vm1 = vm1Env.createArch(32 * 1024 * 1024);
            RiscVArchitecture vm2 = vm2Env.createArch(32 * 1024 * 1024);
            assertTrue(vm1.initialize());
            assertTrue(vm2.initialize());
            try {
                bootToLinuxMode(vm1);
                bootToLinuxMode(vm2);
                drainUartRxBytes(vm1.getUart());
                drainUartRxBytes(vm2.getUart());

                DummyPlayerMP player = makePlayer("Alice", world, 0.5D, 64.5D, 2.0D);
                screen1.handlePlayerClipboard(player, "SECRET_FOR_VM1\r\n", true, true, 1_000_000_000L);

                // VM #1 receives both UART text and OC Bridge UTF-8 signal
                assertEquals("SECRET_FOR_VM1\r", drainUartRxUtf8(vm1.getUart()));
                assertEquals(1, readOcBridgeSignalRing(vm1.getVirtioOcBridge()).size());

                // VM #2 receives ZERO UART bytes, ZERO VirtIO events, ZERO OC bridge signals, ZERO cable broadcasts!
                assertEquals("VM #2 UART must receive 0 bytes", 0, vm2.getUart().getRxCount());
                assertEquals("VM #2 pending console paste must be 0", 0, vm2.getPendingConsolePasteBytes());
                assertEquals("VM #2 VirtIO Input must receive 0 events", 0, vm2.getVirtioInput().getPendingEventCount());
                assertEquals("VM #2 OC Bridge must receive 0 signals", 0,
                    readOcBridgeSignalRing(vm2.getVirtioOcBridge()).size());
                assertTrue("Shared OC cable must receive 0 broadcasts", cableBroadcasts.isEmpty());
            } finally {
                vm1.close();
                vm2.close();
            }
        } finally {
            OcRiscVConfig.enableNativeAccelerator = prevNative;
        }
    }

    // -------------------------------------------------------------------------
    // 6. Concurrency Stress: 2-Thread onClipboard + Drain Exact FIFO Order
    // -------------------------------------------------------------------------

    @Test
    public void testConcurrentClipboardPasteAndDrainPreservesExactFifoOrder() throws Exception {
        boolean prevNative = OcRiscVConfig.enableNativeAccelerator;
        OcRiscVConfig.enableNativeAccelerator = false;
        try {
            Map<String, TileEntity> grid = new HashMap<String, TileEntity>();
            GridWorldScreenT4 screen = new GridWorldScreenT4(grid, 0, 64, 0, BlockScreenT4.META_WALL_SOUTH);
            screen.checkMultiBlock();
            grid.put(GridWorldScreenT4.key(0, 64, 1), new MockOcKeyboardTe("kb-conc", ForgeDirection.SOUTH));
            GridDummyServerWorld world = allocateUninitialized(GridDummyServerWorld.class);
            world.isRemote = false;
            world.teGrid = grid;
            screen.setWorldObj(world);
            final DummyPlayerMP player = makePlayer("Alice", world, 0.5D, 64.5D, 2.0D);

            T4VmFixture vm = new T4VmFixture(screen, true);
            final RiscVArchitecture arch = vm.createArch(32 * 1024 * 1024);
            assertTrue(arch.initialize());
            try {
                bootToLinuxMode(arch);
                final VirtioInputDevice kbd = arch.getVirtioInput();
                final Uart16550Device uart = arch.getUart();
                assertNotNull(kbd);
                assertNotNull(uart);
                drainUartRxBytes(uart);

                final String seq = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ";
                StringBuilder expectedSb = new StringBuilder(seq.length() * 20);
                for (int i = 0; i < 20; i++) {
                    expectedSb.append(seq);
                }
                final String expected = expectedSb.toString();

                // Part A: Pixel Mode 2-thread concurrent paste + drain
                screen.getBuffer()
                    .setDisplayMode(ScreenT4Buffer.MODE_PIXEL);
                arch.flushPendingConsoleOnServerThread();
                final VirtioInputRingReader reader = new VirtioInputRingReader(
                    arch.getCpu()
                        .getRam(),
                    kbd,
                    RamMemory.RAM_BASE + 0x18_0000L,
                    64);
                assertTrue("VirtIO Keyboard must be driver-ready", kbd.isDriverReady());

                final List<int[]> collectedEvents = new ArrayList<int[]>();
                final Throwable[] workerError = new Throwable[1];
                final boolean[] producerDone = new boolean[1];

                Thread vmWorker = new Thread(new Runnable() {

                    @Override
                    public void run() {
                        try {
                            int idle = 0;
                            while (!producerDone[0] || arch.getPendingPixelPasteChars() > 0
                                || kbd.getPendingEventCount() > 0) {
                                invokePollVirtioNet(arch);
                                List<int[]> batch = reader.drainAll();
                                if (!batch.isEmpty()) {
                                    collectedEvents.addAll(batch);
                                    idle = 0;
                                } else if (++idle > 5000) {
                                    break;
                                }
                                Thread.yield();
                            }
                            collectedEvents.addAll(reader.drainAll());
                        } catch (Throwable t) {
                            workerError[0] = t;
                        }
                    }
                }, "test-pixel-vm-worker");
                vmWorker.start();

                int chunkSize = 16;
                for (int off = 0; off < expected.length(); off += chunkSize) {
                    int endIdx = Math.min(off + chunkSize, expected.length());
                    screen.handlePlayerClipboard(
                        player,
                        expected.substring(off, endIdx),
                        off == 0,
                        endIdx == expected.length(),
                        10_000_000_000L + (long) off * 1_000_000L);
                    Thread.yield();
                }
                producerDone[0] = true;
                vmWorker.join(10_000L);
                assertFalse("Pixel VM worker thread must finish", vmWorker.isAlive());
                if (workerError[0] != null) {
                    throw new AssertionError("Pixel VM worker failed", workerError[0]);
                }
                assertEquals("All pixel paste chars must be drained", 0, arch.getPendingPixelPasteChars());
                assertEquals("Pixel mode 2-thread paste must preserve 100% exact FIFO order", expected,
                    decodeUsQwertyEvents(collectedEvents));

                // Part B: Console Mode (UART) 2-thread concurrent paste + drain
                screen.getBuffer()
                    .setDisplayMode(ScreenT4Buffer.MODE_TEXT);
                arch.flushPendingConsoleOnServerThread();
                drainUartRxBytes(uart);

                final ByteArrayOutputStream uartOut = new ByteArrayOutputStream();
                workerError[0] = null;
                producerDone[0] = false;

                Thread consoleWorker = new Thread(new Runnable() {

                    @Override
                    public void run() {
                        try {
                            int idle = 0;
                            while (!producerDone[0] || arch.getPendingConsolePasteBytes() > 0
                                || uart.getRxCount() > 0) {
                                invokePollVirtioNet(arch);
                                byte[] got = drainUartRxBytes(uart);
                                if (got.length > 0) {
                                    uartOut.write(got);
                                    idle = 0;
                                } else if (++idle > 5000) {
                                    break;
                                }
                                Thread.yield();
                            }
                            byte[] tail = drainUartRxBytes(uart);
                            if (tail.length > 0) {
                                uartOut.write(tail);
                            }
                        } catch (Throwable t) {
                            workerError[0] = t;
                        }
                    }
                }, "test-console-vm-worker");
                consoleWorker.start();

                for (int off = 0; off < expected.length(); off += chunkSize) {
                    int endIdx = Math.min(off + chunkSize, expected.length());
                    screen.handlePlayerClipboard(
                        player,
                        expected.substring(off, endIdx),
                        off == 0,
                        endIdx == expected.length(),
                        20_000_000_000L + (long) off * 1_000_000L);
                    Thread.yield();
                }
                producerDone[0] = true;
                consoleWorker.join(10_000L);
                assertFalse("Console VM worker thread must finish", consoleWorker.isAlive());
                if (workerError[0] != null) {
                    throw new AssertionError("Console VM worker failed", workerError[0]);
                }
                assertEquals("All console paste bytes must be drained", 0, arch.getPendingConsolePasteBytes());
                assertEquals(
                    "Console mode 2-thread paste must preserve 100% exact FIFO order",
                    expected,
                    new String(uartOut.toByteArray(), StandardCharsets.UTF_8));
            } finally {
                arch.close();
            }
        } finally {
            OcRiscVConfig.enableNativeAccelerator = prevNative;
        }
    }

    // -------------------------------------------------------------------------
    // Helpers & Headless Test Stubs
    // -------------------------------------------------------------------------

    private static void assertEvent(int[] ev, int type, int code, int value) {
        assertEquals("event type", type, ev[0]);
        assertEquals("event code", code, ev[1]);
        assertEquals("event value", value, ev[2]);
    }

    private static String decodeUsQwertyEvents(List<int[]> events) {
        // Build reverse table from VirtioInputDevice's ASCII table for verification
        char[] unshifted = new char[256];
        char[] shifted = new char[256];
        for (char c = 0x20; c <= 0x7E; c++) {
            int k = VirtioInputDevice.asciiToLinuxKeyCode(c);
            if (VirtioInputDevice.asciiRequiresShift(c)) {
                shifted[k] = c;
            } else {
                unshifted[k] = c;
            }
        }
        unshifted[VirtioInputDevice.KEY_TAB] = '\t';
        unshifted[VirtioInputDevice.KEY_ENTER] = '\n';

        StringBuilder out = new StringBuilder();
        boolean shiftHeld = false;
        for (int i = 0; i < events.size(); i++) {
            int[] ev = events.get(i);
            if (ev[0] == VirtioInputDevice.EV_KEY) {
                if (ev[1] == VirtioInputDevice.KEY_LEFTSHIFT) {
                    shiftHeld = (ev[2] != 0);
                } else if (ev[2] == 1) {
                    char ch = shiftHeld ? shifted[ev[1]] : unshifted[ev[1]];
                    assertTrue("Unexpected Linux key code " + ev[1], ch != 0);
                    out.append(ch);
                }
            }
        }
        assertFalse("Shift must be released at end of stream", shiftHeld);
        return out.toString();
    }

    private static void invokePollVirtioNet(RiscVArchitecture arch) throws Exception {
        Method m = RiscVArchitecture.class.getDeclaredMethod("pollVirtioNet");
        m.setAccessible(true);
        m.invoke(arch);
    }

    private static void invokeDrainConsolePaste(RiscVArchitecture arch, long nowNanos) throws Exception {
        Method m = RiscVArchitecture.class
            .getDeclaredMethod("drainPendingConsolePaste", boolean.class, boolean.class, long.class);
        m.setAccessible(true);
        m.invoke(arch, Boolean.FALSE, Boolean.FALSE, Long.valueOf(nowNanos));
    }

    private static void makeVirtioConsoleReadyWithTx(VirtioConsoleDevice hvc, RiscVArchitecture arch) throws Exception {
        hvc.write32(VirtioConsoleDevice.REG_STATUS, VirtioConsoleDevice.VIRTIO_CONFIG_S_DRIVER_OK);
        long qBase = RamMemory.RAM_BASE + 0x14_0000L;
        hvc.write32(VirtioConsoleDevice.REG_QUEUE_SEL, VirtioConsoleDevice.QUEUE_RX);
        hvc.write32(VirtioConsoleDevice.REG_QUEUE_NUM, 16);
        hvc.write32(VirtioConsoleDevice.REG_QUEUE_DESC_LOW, (int) qBase);
        hvc.write32(VirtioConsoleDevice.REG_QUEUE_DESC_HIGH, (int) (qBase >>> 32));
        hvc.write32(VirtioConsoleDevice.REG_QUEUE_DRIVER_LOW, (int) (qBase + 0x1000L));
        hvc.write32(VirtioConsoleDevice.REG_QUEUE_DRIVER_HIGH, (int) ((qBase + 0x1000L) >>> 32));
        hvc.write32(VirtioConsoleDevice.REG_QUEUE_DEVICE_LOW, (int) (qBase + 0x2000L));
        hvc.write32(VirtioConsoleDevice.REG_QUEUE_DEVICE_HIGH, (int) ((qBase + 0x2000L) >>> 32));
        hvc.write32(VirtioConsoleDevice.REG_QUEUE_READY, 1);

        // Simulate prior hvc0 TX activity so routing selects hvc0 over ttyS0
        Field txActField = VirtioConsoleDevice.class.getDeclaredField("hasTxActivity");
        txActField.setAccessible(true);
        txActField.setBoolean(hvc, true);
        Field lastTxField = RiscVArchitecture.class.getDeclaredField("virtioConsoleLastTx");
        lastTxField.setAccessible(true);
        lastTxField.setBoolean(arch, true);
    }

    private static ByteArrayOutputStream drainVirtioConsolePacedPaste(RiscVArchitecture arch, VirtioConsoleDevice hvc,
        RamMemory ram) throws Exception {
        long qBase = RamMemory.RAM_BASE + 0x14_0000L;
        long descAddr = qBase;
        long availAddr = qBase + 0x1000L;
        long usedAddr = qBase + 0x2000L;
        long dataAddr = qBase + 0x3000L;
        int qNum = 16;
        int availIdx = 0;
        int usedRead = 0;
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        int guard = 0;
        while ((hvc.getPendingRxCount() > 0 || arch.getPendingConsolePasteBytes() > 0) && guard++ < 500) {
            int descSlot = availIdx % qNum;
            long dPtr = descAddr + (long) descSlot * 16L;
            long bufAddr = dataAddr + (long) descSlot * 512L;
            ram.write64(dPtr, bufAddr);
            ram.write32(dPtr + 8L, 512);
            ram.write16(dPtr + 12L, VirtioConsoleDevice.VRING_DESC_F_WRITE);
            ram.write16(dPtr + 14L, 0);
            ram.write16(availAddr + 4L + (long) descSlot * 2L, descSlot);
            availIdx = (availIdx + 1) & 0xFFFF;
            ram.write16(availAddr + 2L, availIdx);

            invokePollVirtioNet(arch);
            assertTrue("hvc0 RX buffer must never exceed 3072 during paced paste", hvc.getPendingRxCount() <= 3072);

            int curUsed = ram.read16(usedAddr + 2L) & 0xFFFF;
            while (usedRead != curUsed) {
                int slot = usedRead % qNum;
                int dIdx = ram.read32(usedAddr + 4L + (long) slot * 8L);
                int len = ram.read32(usedAddr + 4L + (long) slot * 8L + 4L);
                long ptr = dataAddr + (long) dIdx * 512L;
                for (int i = 0; i < len; i++) {
                    out.write(ram.read8(ptr + i) & 0xFF);
                }
                usedRead = (usedRead + 1) & 0xFFFF;
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static List<Object[]> readOcBridgeSignalRing(VirtioOcBridgeDevice dev) throws Exception {
        Field ringField = VirtioOcBridgeDevice.class.getDeclaredField("signalRing");
        ringField.setAccessible(true);
        Deque<?> ring = (Deque<?>) ringField.get(dev);
        List<Object[]> out = new ArrayList<Object[]>();
        for (Object elem : ring) {
            Field nameF = elem.getClass().getDeclaredField("name");
            Field argsF = elem.getClass().getDeclaredField("args");
            nameF.setAccessible(true);
            argsF.setAccessible(true);
            out.add(new Object[] { nameF.get(elem), argsF.get(elem) });
        }
        return out;
    }

    private static byte[] drainUartRxBytes(Uart16550Device uart) {
        byte[] out = new byte[uart.getRxCount()];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) (uart.read8(Uart16550Device.REG_RBR_THR_DLL) & 0xFF);
        }
        return out;
    }

    private static String drainUartRxUtf8(Uart16550Device uart) {
        return new String(drainUartRxBytes(uart), StandardCharsets.UTF_8);
    }

    private static void bootToLinuxMode(RiscVArchitecture arch) {
        boolean syncReturn = false;
        for (int tick = 0; tick < 20 && !arch.isLinuxMode(); tick++) {
            ExecutionResult res = arch.runThreaded(syncReturn);
            if (res instanceof ExecutionResult.SynchronizedCall) {
                arch.runSynchronized();
                syncReturn = true;
            } else {
                syncReturn = false;
            }
        }
        assertTrue("Architecture must enter Linux mode", arch.isLinuxMode());
    }

    private static byte[] buildMinimalWfiLinuxImage() {
        byte[] img = new byte[64];
        // wfi = 0x10500073, j -4 = 0xffdff06f
        putLe32(img, 0, 0x1050_0073);
        putLe32(img, 4, 0xFFDF_F06F);
        putLe64(img, 8, 0x200000L);
        putLe64(img, 16, 64L);
        img[48] = 'R';
        img[49] = 'I';
        img[50] = 'S';
        img[51] = 'C';
        img[52] = 'V';
        return img;
    }

    private static void putLe32(byte[] buf, int off, int val) {
        buf[off] = (byte) (val & 0xFF);
        buf[off + 1] = (byte) ((val >>> 8) & 0xFF);
        buf[off + 2] = (byte) ((val >>> 16) & 0xFF);
        buf[off + 3] = (byte) ((val >>> 24) & 0xFF);
    }

    private static void putLe64(byte[] buf, int off, long val) {
        putLe32(buf, off, (int) val);
        putLe32(buf, off + 4, (int) (val >>> 32));
    }

    private static void injectMockScreenNode(TileEntityScreenT4 screen, final String addr,
        final List<String> broadcastSignals) throws Exception {
        final Network dummyNet = (Network) Proxy.newProxyInstance(
            Network.class.getClassLoader(),
            new Class<?>[] { Network.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    return null;
                }
            });
        Component mockNode = (Component) Proxy.newProxyInstance(
            Component.class.getClassLoader(),
            new Class<?>[] { Component.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    String n = method.getName();
                    if ("address".equals(n)) return addr;
                    if ("network".equals(n)) return dummyNet;
                    if ("sendToReachable".equals(n) && args != null
                        && args.length >= 2
                        && args[1] instanceof Object[]) {
                        Object[] sigArgs = (Object[]) args[1];
                        StringBuilder sb = new StringBuilder();
                        for (int i = 0; i < sigArgs.length; i++) {
                            if (i > 0) sb.append('|');
                            sb.append(sigArgs[i]);
                        }
                        broadcastSignals.add(sb.toString());
                    }
                    return null;
                }
            });
        Field nodeField = TileEntityScreenT4.class.getDeclaredField("screenNode");
        nodeField.setAccessible(true);
        nodeField.set(screen, mockNode);
    }

    private static DummyPlayerMP makePlayer(String name, World world, double x, double y, double z) throws Exception {
        DummyPlayerMP p = allocateUninitialized(DummyPlayerMP.class);
        p.name = name;
        p.id = UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8));
        p.worldObj = world;
        p.posX = x;
        p.posY = y;
        p.posZ = z;
        p.isDead = false;
        return p;
    }

    @SuppressWarnings("unchecked")
    private static <T> T allocateUninitialized(Class<T> clazz) throws Exception {
        Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        sun.misc.Unsafe unsafe = (sun.misc.Unsafe) f.get(null);
        return (T) unsafe.allocateInstance(clazz);
    }

    private static final class VirtioInputRingReader {

        private final RamMemory ram;
        private final VirtioInputDevice dev;
        private final long descAddr;
        private final long availAddr;
        private final long usedAddr;
        private final long dataBase;
        private final int qNum;
        private int availIdx;
        private int usedRead;

        VirtioInputRingReader(RamMemory ram, VirtioInputDevice dev, long qBase, int qNum) {
            this.ram = ram;
            this.dev = dev;
            this.descAddr = qBase;
            this.availAddr = qBase + 0x1000L;
            this.usedAddr = qBase + 0x2000L;
            this.dataBase = qBase + 0x3000L;
            this.qNum = qNum;
            dev.write32(VirtioInputDevice.REG_STATUS, VirtioInputDevice.VIRTIO_CONFIG_S_ACKNOWLEDGE);
            dev.write32(VirtioInputDevice.REG_QUEUE_SEL, VirtioInputDevice.QUEUE_EVENT);
            dev.write32(VirtioInputDevice.REG_QUEUE_NUM, qNum);
            dev.write32(VirtioInputDevice.REG_QUEUE_DESC_LOW, (int) descAddr);
            dev.write32(VirtioInputDevice.REG_QUEUE_DESC_HIGH, (int) (descAddr >>> 32));
            dev.write32(VirtioInputDevice.REG_QUEUE_DRIVER_LOW, (int) availAddr);
            dev.write32(VirtioInputDevice.REG_QUEUE_DRIVER_HIGH, (int) (availAddr >>> 32));
            dev.write32(VirtioInputDevice.REG_QUEUE_DEVICE_LOW, (int) usedAddr);
            dev.write32(VirtioInputDevice.REG_QUEUE_DEVICE_HIGH, (int) (usedAddr >>> 32));
            dev.write32(VirtioInputDevice.REG_QUEUE_READY, 1);
            dev.write32(
                VirtioInputDevice.REG_STATUS,
                VirtioInputDevice.VIRTIO_CONFIG_S_ACKNOWLEDGE | VirtioInputDevice.VIRTIO_CONFIG_S_DRIVER
                    | VirtioInputDevice.VIRTIO_CONFIG_S_FEATURES_OK
                    | VirtioInputDevice.VIRTIO_CONFIG_S_DRIVER_OK);
        }

        private void collectUsedEvents(List<int[]> out) throws Exception {
            int curUsed = ram.read16(usedAddr + 2L) & 0xFFFF;
            while (usedRead != curUsed) {
                int slot = usedRead % qNum;
                int descIdx = ram.read32(usedAddr + 4L + (long) slot * 8L);
                long evAddr = dataBase + (long) descIdx * 8L;
                int type = ram.read16(evAddr) & 0xFFFF;
                int code = ram.read16(evAddr + 2L) & 0xFFFF;
                int val = ram.read32(evAddr + 4L);
                out.add(new int[] { type, code, val });
                usedRead = (usedRead + 1) & 0xFFFF;
            }
        }

        List<int[]> drainAll() throws Exception {
            List<int[]> out = new ArrayList<int[]>();
            collectUsedEvents(out);
            int guard = 0;
            while (dev.getPendingEventCount() > 0 && guard++ < 100) {
                for (int i = 0; i < qNum; i++) {
                    long dPtr = descAddr + (long) i * 16L;
                    ram.write64(dPtr, dataBase + (long) i * 8L);
                    ram.write32(dPtr + 8L, 8);
                    ram.write16(dPtr + 12L, VirtioInputDevice.VRING_DESC_F_WRITE);
                    ram.write16(dPtr + 14L, 0);
                    ram.write16(availAddr + 4L + (long) ((availIdx + i) % qNum) * 2L, i);
                }
                availIdx = (availIdx + qNum) & 0xFFFF;
                ram.write16(availAddr + 2L, availIdx);
                dev.flushPendingEvents();
                collectUsedEvents(out);
            }
            return out;
        }
    }

    private static final class RecordingClipboardListener implements TileEntityScreenT4.ClipboardInputListener {

        private final List<String> log;

        RecordingClipboardListener(List<String> log) {
            this.log = log;
        }

        @Override
        public void onClipboard(String text, String playerName, boolean start, boolean end) {
            log.add(playerName + ":" + start + ":" + end + ":" + text);
        }

        @Override
        public void onKeyEvent(int lwjglKeyCode, int linuxKeyCode, char typedChar, boolean pressed, int modifiers) {}

        @Override
        public void onMouseMove(int px, int py, int screenWidth, int screenHeight, int heldButton, int keyMods) {}

        @Override
        public void onMouseButton(int button, boolean pressed, int px, int py, int screenWidth, int screenHeight,
            int keyMods) {}

        @Override
        public void onMouseScroll(int delta, int px, int py, int screenWidth, int screenHeight, int keyMods) {}
    }

    private static final class GridDummyServerWorld extends World {

        Map<String, TileEntity> teGrid;

        private GridDummyServerWorld() {
            super(null, null, (net.minecraft.world.WorldProvider) null, null, null);
        }

        @Override
        public boolean blockExists(int x, int y, int z) {
            return teGrid != null && teGrid.containsKey(GridWorldScreenT4.key(x, y, z));
        }

        @Override
        public TileEntity getTileEntity(int x, int y, int z) {
            return (teGrid != null) ? teGrid.get(GridWorldScreenT4.key(x, y, z)) : null;
        }

        @Override
        protected net.minecraft.world.chunk.IChunkProvider createChunkProvider() {
            return null;
        }

        @Override
        protected int func_152379_p() {
            return 0;
        }

        @Override
        public net.minecraft.entity.Entity getEntityByID(int id) {
            return null;
        }
    }

    private static final class DummyPlayerMP extends EntityPlayerMP {

        UUID id;
        String name;

        private DummyPlayerMP() {
            super(null, null, new GameProfile(UUID.randomUUID(), "Tester"), null);
        }

        @Override
        public UUID getUniqueID() {
            return id;
        }

        @Override
        public String getCommandSenderName() {
            return name;
        }
    }

    private static final class MockOcKeyboardTe extends TileEntity implements Environment, SidedEnvironment {

        private final ForgeDirection blockedSide;
        private final Component compNode;

        MockOcKeyboardTe(final String address, ForgeDirection blockedSide) {
            this.blockedSide = blockedSide;
            this.compNode = (Component) Proxy.newProxyInstance(
                Component.class.getClassLoader(),
                new Class<?>[] { Component.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String n = method.getName();
                        if ("name".equals(n)) return "keyboard";
                        if ("address".equals(n)) return address;
                        if ("host".equals(n)) return MockOcKeyboardTe.this;
                        return null;
                    }
                });
        }

        @Override
        public Node node() {
            return compNode;
        }

        @Override
        public void onConnect(Node node) {}

        @Override
        public void onDisconnect(Node node) {}

        @Override
        public void onMessage(Message message) {}

        @Override
        public Node sidedNode(ForgeDirection side) {
            return canConnect(side) ? compNode : null;
        }

        @Override
        public boolean canConnect(ForgeDirection side) {
            return side != null && side != ForgeDirection.UNKNOWN && side != blockedSide;
        }
    }

    private static final class GridWorldScreenT4 extends TileEntityScreenT4 {

        private final Map<String, TileEntity> teGrid;

        GridWorldScreenT4(Map<String, TileEntity> teGrid, int x, int y, int z, int orientationMeta) {
            super();
            this.teGrid = teGrid;
            this.xCoord = x;
            this.yCoord = y;
            this.zCoord = z;
            setOrientationMeta(orientationMeta);
            teGrid.put(key(x, y, z), this);
        }

        static String key(int x, int y, int z) {
            return x + "," + y + "," + z;
        }

        @Override
        protected TileEntity getTileEntityAt(int x, int y, int z) {
            TileEntity te = teGrid.get(key(x, y, z));
            return (te != null && !te.isInvalid()) ? te : null;
        }
    }

    private static final class T4VmFixture {

        final Machine machine;
        final Map<String, String> components = new HashMap<String, String>();
        final Map<String, Component> compNodes = new HashMap<String, Component>();
        final Deque<Signal> signals = new ArrayDeque<Signal>();
        long worldTime = 1L;

        T4VmFixture(final TileEntityScreenT4 screenT4, final boolean withOcBridge) {
            final byte[] kernelImage = buildMinimalWfiLinuxImage();
            components.put("eeprom-1", "eeprom");
            components.put("fs-kernel", "filesystem");
            components.put("gpu-t4", "gpu");
            components.put("screen-t4-1", TileEntityScreenT4.COMPONENT_NAME);
            if (withOcBridge) {
                components.put("oc-bridge-1", OcBridgeEnvironment.COMPONENT_NAME);
            }

            final int[] fsCursor = new int[1];
            final Environment emptyEnv = new Environment() {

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
            };

            final Network net = (Network) Proxy.newProxyInstance(
                Network.class.getClassLoader(),
                new Class<?>[] { Network.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object p, Method m, Object[] a) {
                        if ("node".equals(m.getName()) && a != null && a.length == 1) {
                            return compNodes.get(a[0]);
                        }
                        return null;
                    }
                });

            compNodes.put("fs-kernel", makeComp("fs-kernel", "filesystem", emptyEnv, net));
            compNodes.put("gpu-t4", makeComp("gpu-t4", "gpu", emptyEnv, net));
            compNodes.put("screen-t4-1", makeComp("screen-t4-1", TileEntityScreenT4.COMPONENT_NAME, screenT4, net));
            if (withOcBridge) {
                OcBridgeEnvironment bridgeEnv = new OcBridgeEnvironment(null);
                compNodes.put("oc-bridge-1", makeComp("oc-bridge-1", OcBridgeEnvironment.COMPONENT_NAME, bridgeEnv, net));
            }

            final Node machineNode = (Node) Proxy.newProxyInstance(
                Node.class.getClassLoader(),
                new Class<?>[] { Node.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object p, Method m, Object[] a) {
                        if ("network".equals(m.getName())) return net;
                        if ("address".equals(m.getName())) return "vm-node-1";
                        return null;
                    }
                });

            final MachineHost host = (MachineHost) Proxy.newProxyInstance(
                MachineHost.class.getClassLoader(),
                new Class<?>[] { MachineHost.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object p, Method m, Object[] a) {
                        String n = m.getName();
                        if ("internalComponents".equals(n)) return Collections.emptyList();
                        if ("componentSlot".equals(n)) return Integer.valueOf(-1);
                        return null;
                    }
                });

            this.machine = (Machine) Proxy.newProxyInstance(
                Machine.class.getClassLoader(),
                new Class<?>[] { Machine.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object p, Method m, Object[] a) {
                        String n = m.getName();
                        if ("node".equals(n)) return machineNode;
                        if ("host".equals(n)) return host;
                        if ("components".equals(n)) return components;
                        if ("worldTime".equals(n)) return Long.valueOf(worldTime);
                        if ("isRunning".equals(n)) return Boolean.TRUE;
                        if ("isPaused".equals(n)) return Boolean.FALSE;
                        if ("popSignal".equals(n)) return signals.pollFirst();
                        if ("invoke".equals(n) && a != null && a.length >= 3) {
                            String addr = String.valueOf(a[0]);
                            String method = String.valueOf(a[1]);
                            if ("eeprom-1".equals(addr) && "get".equals(method)) {
                                return new Object[] { "OCLINUX1".getBytes(StandardCharsets.US_ASCII) };
                            }
                            if ("fs-kernel".equals(addr)) {
                                Object[] callArgs = (a[2] instanceof Object[]) ? (Object[]) a[2] : new Object[0];
                                if ("exists".equals(method)) {
                                    String path = callArgs.length > 0 ? String.valueOf(callArgs[0]) : "";
                                    return new Object[] { Boolean.valueOf("/boot/Image".equals(path)) };
                                }
                                if ("isDirectory".equals(method)) {
                                    String path = callArgs.length > 0 ? String.valueOf(callArgs[0]) : "";
                                    return new Object[] { Boolean.valueOf("/boot".equals(path) || "/".equals(path)) };
                                }
                                if ("size".equals(method)) {
                                    return new Object[] { Long.valueOf(kernelImage.length) };
                                }
                                if ("open".equals(method)) {
                                    fsCursor[0] = 0;
                                    return new Object[] { Integer.valueOf(1) };
                                }
                                if ("read".equals(method)) {
                                    if (fsCursor[0] >= kernelImage.length) {
                                        return new Object[] { null };
                                    }
                                    int rem = kernelImage.length - fsCursor[0];
                                    byte[] chunk = new byte[rem];
                                    System.arraycopy(kernelImage, fsCursor[0], chunk, 0, rem);
                                    fsCursor[0] = kernelImage.length;
                                    return new Object[] { chunk };
                                }
                                if ("close".equals(method)) {
                                    return new Object[0];
                                }
                                if ("list".equals(method)) {
                                    String path = callArgs.length > 0 ? String.valueOf(callArgs[0]) : "";
                                    if ("/boot".equals(path)) {
                                        return new Object[] { new String[] { "Image" } };
                                    }
                                    return new Object[] { new String[0] };
                                }
                            }
                        }
                        if ("beep".equals(n) || "crash".equals(n)) return Boolean.FALSE;
                        return defaultReturn(m.getReturnType());
                    }
                });
        }

        private static Object defaultReturn(Class<?> retType) {
            if (retType == boolean.class) return Boolean.FALSE;
            if (retType == byte.class) return Byte.valueOf((byte) 0);
            if (retType == short.class) return Short.valueOf((short) 0);
            if (retType == int.class) return Integer.valueOf(0);
            if (retType == long.class) return Long.valueOf(0L);
            if (retType == float.class) return Float.valueOf(0.0F);
            if (retType == double.class) return Double.valueOf(0.0D);
            if (retType == char.class) return Character.valueOf('\0');
            return null;
        }

        private static Component makeComp(final String addr, final String name, final Environment host,
            final Network net) {
            return (Component) Proxy.newProxyInstance(
                Component.class.getClassLoader(),
                new Class<?>[] { Component.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object p, Method m, Object[] a) {
                        String mn = m.getName();
                        if ("address".equals(mn)) return addr;
                        if ("name".equals(mn)) return name;
                        if ("host".equals(mn)) return host;
                        if ("network".equals(mn)) return net;
                        if ("canBeSeenFrom".equals(mn)) return Boolean.TRUE;
                        return null;
                    }
                });
        }

                RiscVArchitecture createArch(final long ramBytes) {
            return new RiscVArchitecture(machine) {

                @Override
                protected long computeInstalledMemoryBytes(Iterable<ItemStack> comps) {
                    return ramBytes;
                }
            };
        }
    }

    @Test
    public void testConcurrentOnClipboardAndDrainStrictFifoOrder() throws Exception {
        boolean prevNative = OcRiscVConfig.enableNativeAccelerator;
        OcRiscVConfig.enableNativeAccelerator = false;
        try {
            Map<String, TileEntity> grid = new HashMap<String, TileEntity>();
            final GridWorldScreenT4 screen = new GridWorldScreenT4(grid, 0, 64, 0, BlockScreenT4.META_WALL_SOUTH);
            screen.checkMultiBlock();
            grid.put(GridWorldScreenT4.key(0, 64, 1), new MockOcKeyboardTe("kb-conc", ForgeDirection.SOUTH));
            GridDummyServerWorld world = allocateUninitialized(GridDummyServerWorld.class);
            world.isRemote = false;
            world.teGrid = grid;
            screen.setWorldObj(world);
            final DummyPlayerMP player = makePlayer("ConcTester", world, 0.5D, 64.5D, 2.0D);

            T4VmFixture vm = new T4VmFixture(screen, true);
            final RiscVArchitecture arch = vm.createArch(32 * 1024 * 1024);
            assertTrue(arch.initialize());
            try {
                bootToLinuxMode(arch);
                final Uart16550Device uart = arch.getUart();
                assertNotNull(uart);
                drainUartRxBytes(uart);

                // Console-mode 2-thread concurrency stress: producer calls handlePlayerClipboard -> onClipboard,
                // consumer concurrently invokes drainPendingConsolePaste.
                final int totalChunks = 200;
                final StringBuilder expectedConsole = new StringBuilder();
                final List<String> consoleChunks = new ArrayList<String>(totalChunks);
                for (int i = 0; i < totalChunks; i++) {
                    String chunk = String.format("[%03d:abcXYZ]", Integer.valueOf(i));
                    consoleChunks.add(chunk);
                    expectedConsole.append(chunk);
                }

                final Throwable[] threadErr = new Throwable[2];
                final StringBuilder actualConsole = new StringBuilder();
                final boolean[] producerDone = new boolean[1];

                Thread producer = new Thread(new Runnable() {

                    @Override
                    public void run() {
                        try {
                            long t = 1_000_000_000L;
                            for (int i = 0; i < totalChunks; i++) {
                                t += 10_000_000L;
                                screen.handlePlayerClipboard(
                                    player,
                                    consoleChunks.get(i),
                                    i == 0,
                                    i == totalChunks - 1,
                                    t);
                            }
                        } catch (Throwable t) {
                            threadErr[0] = t;
                        } finally {
                            producerDone[0] = true;
                        }
                    }
                }, "clipboard-console-producer");

                Thread consumer = new Thread(new Runnable() {

                    @Override
                    public void run() {
                        try {
                            long now = System.nanoTime();
                            while (!producerDone[0] || arch.getPendingConsolePasteBytes() > 0) {
                                invokeDrainConsolePaste(arch, now);
                                String got = drainUartRxUtf8(uart);
                                if (!got.isEmpty()) {
                                    actualConsole.append(got);
                                }
                                Thread.yield();
                            }
                            for (int k = 0; k < 20; k++) {
                                invokeDrainConsolePaste(arch, System.nanoTime());
                                String got = drainUartRxUtf8(uart);
                                if (!got.isEmpty()) {
                                    actualConsole.append(got);
                                }
                            }
                        } catch (Throwable t) {
                            threadErr[1] = t;
                        }
                    }
                }, "clipboard-console-consumer");

                producer.start();
                consumer.start();
                producer.join(10_000L);
                consumer.join(10_000L);
                assertFalse("Producer thread must finish", producer.isAlive());
                assertFalse("Consumer thread must finish", consumer.isAlive());
                if (threadErr[0] != null) {
                    throw new AssertionError("Producer failed", threadErr[0]);
                }
                if (threadErr[1] != null) {
                    throw new AssertionError("Consumer failed", threadErr[1]);
                }
                assertEquals(
                    "Concurrent console clipboard paste must preserve 100% exact FIFO character order",
                    expectedConsole.toString(),
                    actualConsole.toString());
            } finally {
                arch.close();
            }
        } finally {
            OcRiscVConfig.enableNativeAccelerator = prevNative;
        }
    }
}
