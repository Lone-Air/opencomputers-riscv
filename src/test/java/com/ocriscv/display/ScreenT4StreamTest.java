package com.ocriscv.display;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.Deflater;

import net.minecraft.block.Block;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.World;
import net.minecraft.world.WorldProvider;
import net.minecraft.world.chunk.IChunkProvider;

import org.junit.After;
import org.junit.Test;

import com.mojang.authlib.GameProfile;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;

/**
 * Comprehensive unit &amp; stress tests for Tier 4 Screen Stream V3 graphics transport
 * ({@link ScreenT4StreamCodec}, {@link ScreenT4ClientStream}, {@link ScreenT4StreamExecutor},
 * {@link PacketScreenT4StreamChunk}, {@link PacketScreenT4StreamAck}, dirty-band upload helpers,
 * and {@link TileEntityScreenT4} streaming integration).
 */
public class ScreenT4StreamTest {

    @After
    public void tearDownExecutor() {
        ScreenT4StreamExecutor.shutdown();
    }

    // -------------------------------------------------------------------------
    // 1. All 6 Opcodes Bit-Exact Round-Trip + Bandwidth Savings Benchmarks
    // -------------------------------------------------------------------------

    @Test
    public void testAllSixOpcodesRoundTripAndCompressionStats() {
        final int w = 256;
        final int h = 256;
        final int tilesX = w / ScreenT4Buffer.TILE_SIZE;
        final int tilesY = h / ScreenT4Buffer.TILE_SIZE;
        final int totalTiles = tilesX * tilesY;

        ScreenT4Buffer src = new ScreenT4Buffer(w, h);
        ScreenT4Buffer dst = new ScreenT4Buffer(w, h);

        int[] refPixels = new int[w * h];
        long[] refHashes = new long[totalTiles];
        boolean[] refValid = new boolean[totalTiles];
        long[] lossyBits = new long[Math.max(1, (totalTiles + 63) >>> 6)];

        // Frame 1 (Keyframe): compose tiles exercising SOLID, PALETTE-4, PALETTE-8, RAW
        src.clear(0x102030); // SOLID tiles everywhere by default

        // Tile (1, 0): 8-color anti-aliased text / UI tile -> OP_PALETTE_TILE (4-bit)
        int[] pal4Colors = new int[] { 0x111111, 0x333333, 0x555555, 0x777777, 0x999999, 0xBBBBBB, 0xDDDDDD, 0xFFFFFF };
        for (int y = 0; y < 32; y++) {
            for (int x = 32; x < 64; x++) {
                src.setPixel(x, y, pal4Colors[(x * 3 + y * 5) & 7]);
            }
        }

        // Tile (2, 0): 64-color UI gradient/icon tile -> OP_PALETTE_TILE (8-bit)
        for (int y = 0; y < 32; y++) {
            for (int x = 64; x < 96; x++) {
                int idx = ((x - 64) + (y * 2)) & 63;
                src.setPixel(x, y, ((idx * 4) << 16) | ((255 - idx * 3) << 8) | ((idx * 7) & 0xFF));
            }
        }

        // Tile (3, 0): > 256 unique random colors -> OP_RAW_DEFLATE
        Random rng = new Random(0x5EED_1234L);
        for (int y = 0; y < 32; y++) {
            for (int x = 96; x < 128; x++) {
                src.setPixel(x, y, rng.nextInt(0x100_0000));
            }
        }

        int[] snap1 = src.snapshotPixelsForStream(null, null);
        ScreenT4StreamCodec.EncodedFrame kf = ScreenT4StreamCodec
            .encodeFrame(snap1, w, h, null, refPixels, refHashes, refValid, true, false, Integer.MAX_VALUE, lossyBits);
        assertNotNull(kf);
        assertTrue(kf.keyframe);
        assertFalse(kf.lossy);
        assertTrue("Expected OP_SOLID_TILE", kf.solidTileCount > 0);
        assertTrue("Expected 4-bit OP_PALETTE_TILE", kf.palette4TileCount >= 1);
        assertTrue("Expected 8-bit OP_PALETTE_TILE", kf.palette8TileCount >= 1);
        assertTrue("Expected OP_RAW_DEFLATE", kf.rawTileCount >= 1);

        ScreenT4StreamCodec.DecodeResult dec1 = ScreenT4StreamCodec.decodeAndApply(dst, w, h, kf.compressedPayload);
        assertTrue(dec1.valid);
        assertTrue(dec1.keyframe);
        assertBuffersExactEqual(src, dst);

        // Frame 2 (P-frame): modify a small cursor overlay (10x10 = 100/1024 px changed, > 90% unchanged!)
        // on the high-entropy tile (3, 0) -> must choose OP_DELTA_XOR_DEFLATE!
        long[] dirty2 = new long[lossyBits.length];
        for (int y = 8; y < 18; y++) {
            for (int x = 104; x < 114; x++) {
                src.setPixel(x, y, 0xFF00AA);
            }
        }
        int tid30 = 3; // tx=3, ty=0
        dirty2[tid30 >>> 6] |= (1L << (tid30 & 63));
        // Also mark an unchanged tile (0, 0) dirty to verify 64-bit hash dedup skips it!
        dirty2[0] |= 1L;

        int[] snap2 = src.snapshotPixelsForStream(null, null);
        ScreenT4StreamCodec.EncodedFrame pfXor = ScreenT4StreamCodec.encodeFrame(
            snap2,
            w,
            h,
            dirty2,
            refPixels,
            refHashes,
            refValid,
            false,
            false,
            Integer.MAX_VALUE,
            lossyBits);
        assertNotNull(pfXor);
        assertFalse(pfXor.keyframe);
        assertEquals("Expected OP_DELTA_XOR_DEFLATE for cursor over noisy tile", 1, pfXor.xorTileCount);
        assertEquals("Expected unchanged tile to be skipped by 64-bit hash", 1, pfXor.hashSkippedCount);
        assertTrue(
            "XOR cursor overlay should compress well below raw tile (3072 B), got " + pfXor.compressedPayload.length,
            pfXor.compressedPayload.length < 512);

        ScreenT4StreamCodec.DecodeResult dec2 = ScreenT4StreamCodec.decodeAndApply(dst, w, h, pfXor.compressedPayload);
        assertTrue(dec2.valid);
        assertEquals("dirtyMinY should match tile row 0", 0, dec2.dirtyMinY);
        assertEquals("dirtyMaxY should match tile row 0 end", 31, dec2.dirtyMaxY);
        assertBuffersExactEqual(src, dst);

        // Frame 3 (Turbo high-motion OP_RGB565_FAST + idle lossless refinement)
        // Fill tile (4, 0) with >256 unique non-RGB565-aligned colors (low bits set!)
        for (int y = 0; y < 32; y++) {
            for (int x = 128; x < 160; x++) {
                int r = ((x * 7 + y * 3) & 0xF8) | 0x03;
                int g = ((x * 5 + y * 11) & 0xFC) | 0x01;
                int b = ((x * 13 + y * 2) & 0xF8) | 0x05;
                src.setPixel(x, y, (r << 16) | (g << 8) | b);
            }
        }
        long[] dirty3 = new long[lossyBits.length];
        int tid40 = 4;
        dirty3[tid40 >>> 6] |= (1L << (tid40 & 63));
        int[] snap3 = src.snapshotPixelsForStream(null, null);
        // lossyBudgetBytes=0 forces OP_RGB565_FAST on high-entropy tile
        ScreenT4StreamCodec.EncodedFrame pfLossy = ScreenT4StreamCodec
            .encodeFrame(snap3, w, h, dirty3, refPixels, refHashes, refValid, false, true, 0, lossyBits);
        assertNotNull(pfLossy);
        assertTrue(pfLossy.lossy);
        assertEquals(1, pfLossy.rgb565TileCount);
        assertTrue("Lossy tile bit must be recorded for idle refinement", (lossyBits[0] & (1L << tid40)) != 0L);

        ScreenT4StreamCodec.DecodeResult dec3 = ScreenT4StreamCodec.decodeAndApply(dst, w, h, pfLossy.compressedPayload);
        assertTrue(dec3.valid);
        assertTrue(dec3.lossy);
        // Verify RGB565 approximation is close (<= 8 per channel) but not bit-exact yet
        int diffCount = countDifferingPixels(src, dst);
        assertTrue("Expected RGB565 quantization differences before refinement", diffCount > 0);
        assertMaxChannelDelta(src, dst, 8);

        // Idle lossless refinement pass using lossyBits with allowLossyRgb565 = false
        long[] refineDirty = Arrays.copyOf(lossyBits, lossyBits.length);
        ScreenT4StreamCodec.EncodedFrame pfRefine = ScreenT4StreamCodec.encodeFrame(
            snap3,
            w,
            h,
            refineDirty,
            refPixels,
            refHashes,
            refValid,
            false,
            false,
            Integer.MAX_VALUE,
            lossyBits);
        assertNotNull(pfRefine);
        assertFalse(pfRefine.lossy);
        assertEquals(0, pfRefine.rgb565TileCount);
        assertEquals("Lossy bit must be cleared after lossless refinement", 0L, lossyBits[0]);

        ScreenT4StreamCodec.DecodeResult dec4 = ScreenT4StreamCodec
            .decodeAndApply(dst, w, h, pfRefine.compressedPayload);
        assertTrue(dec4.valid);
        assertBuffersExactEqual(src, dst);
    }

    @Test
    public void testCopyRectScrollDetectionOver10xBandwidthSavings() {
        final int w = 640;
        final int h = 480;
        final int tilesX = (w + 31) / 32;
        final int tilesY = (h + 31) / 32;
        final int totalTiles = tilesX * tilesY;

        ScreenT4Buffer src = new ScreenT4Buffer(w, h);
        ScreenT4Buffer dst = new ScreenT4Buffer(w, h);
        int[] refPixels = new int[w * h];
        long[] refHashes = new long[totalTiles];
        boolean[] refValid = new boolean[totalTiles];

        // Render rich multi-color terminal/desktop rows with unique textured content per row
        Random rng = new Random(0xC0FFEE42L);
        for (int y = 0; y < h; y++) {
            int rowTint = (y * 17) & 0xFF;
            for (int x = 0; x < w; x++) {
                int c = ((rowTint ^ (x * 3)) << 16) | (((rng.nextInt(256) ^ y) & 0xFF) << 8)
                    | ((x + y * 13) & 0xFF);
                src.setPixel(x, y, c);
            }
        }

        // Keyframe baseline
        int[] snap0 = src.snapshotPixelsForStream(null, null);
        ScreenT4StreamCodec.EncodedFrame kf = ScreenT4StreamCodec
            .encodeFrame(snap0, w, h, null, refPixels, refHashes, refValid, true, false, Integer.MAX_VALUE, null);
        assertNotNull(kf);
        assertTrue(ScreenT4StreamCodec.decodeAndApply(dst, w, h, kf.compressedPayload).valid);
        assertBuffersExactEqual(src, dst);

        // Scroll up by 16 pixels (standard Linux console scroll!) and draw 16 new rows at bottom
        src.copyRect(0, 16, w, h - 16, 0, 0);
        src.fillRect(0, h - 16, w, 16, 0x001824);
        src.renderTextString(1, (h / 16) - 1, "root@ocriscv:~# dmesg | tail -n 1", 0x55FF55, 0x001824);

        long[] allDirty = new long[(totalTiles + 63) >>> 6];
        Arrays.fill(allDirty, -1L);
        int[] snapScroll16 = src.snapshotPixelsForStream(null, null);
        ScreenT4StreamCodec.EncodedFrame scrollFrame16 = ScreenT4StreamCodec.encodeFrame(
            snapScroll16,
            w,
            h,
            allDirty,
            refPixels,
            refHashes,
            refValid,
            false,
            false,
            Integer.MAX_VALUE,
            null);
        assertNotNull(scrollFrame16);
        assertEquals("Expected 1 OP_COPY_RECT for -16px scroll", 1, scrollFrame16.copyRectCount);
        assertTrue("Expected >90% tiles skipped via hash dedup after COPY_RECT", scrollFrame16.hashSkippedCount > 250);

        int rawFrameBytes = w * h * 3;
        double ratio16 = (double) rawFrameBytes / (double) scrollFrame16.compressedPayload.length;
        assertTrue(
            "Expected >10x bandwidth savings on 16px scroll (got " + String.format("%.1f", ratio16) + "x, "
                + scrollFrame16.compressedPayload.length + " B vs " + rawFrameBytes + " B raw)",
            ratio16 > 10.0D);
        System.out.println(
            "[StreamV3] 640x480 -16px scroll: " + scrollFrame16.compressedPayload.length + " B compressed vs "
                + rawFrameBytes + " B raw (" + String.format("%.1f", ratio16) + "x savings, hashSkipped="
                + scrollFrame16.hashSkippedCount + ")");

        ScreenT4StreamCodec.DecodeResult dec16 = ScreenT4StreamCodec
            .decodeAndApply(dst, w, h, scrollFrame16.compressedPayload);
        assertTrue(dec16.valid);
        assertBuffersExactEqual(src, dst);

        // Also test dynamic non-standard vertical shift (+20px scroll down, not in common shifts!)
        src.copyRect(0, 0, w, h - 20, 0, 20);
        src.fillRect(0, 0, w, 20, 0x201030);
        int[] snapScroll20 = src.snapshotPixelsForStream(null, null);
        ScreenT4StreamCodec.EncodedFrame scrollFrame20 = ScreenT4StreamCodec.encodeFrame(
            snapScroll20,
            w,
            h,
            allDirty,
            refPixels,
            refHashes,
            refValid,
            false,
            false,
            Integer.MAX_VALUE,
            null);
        assertNotNull(scrollFrame20);
        assertEquals("Expected dynamic middle-row OP_COPY_RECT for +20px shift", 1, scrollFrame20.copyRectCount);
        double ratio20 = (double) rawFrameBytes / (double) scrollFrame20.compressedPayload.length;
        assertTrue("Expected >10x bandwidth savings on dynamic +20px scroll", ratio20 > 10.0D);
        assertTrue(ScreenT4StreamCodec.decodeAndApply(dst, w, h, scrollFrame20.compressedPayload).valid);
        assertBuffersExactEqual(src, dst);
    }

    // -------------------------------------------------------------------------
    // 2. 1920x1200 Keyframe & Full-Motion MTU Chunking (<= 24 KiB) + Tear-Free Reassembly
    // -------------------------------------------------------------------------

    @Test
    public void test1920x1200MtuChunkingAndTearFreeReassembly() {
        final int w = 1920;
        final int h = 1200;
        ScreenT4Buffer src = new ScreenT4Buffer(w, h);
        ScreenT4Buffer dst = new ScreenT4Buffer(w, h);

        // High-entropy full-motion 1920x1200 frame forcing multi-chunk MTU slicing
        Random rng = new Random(0x1920_1200L);
        int[] rawPixels = new int[w * h];
        for (int i = 0; i < rawPixels.length; i++) {
            // Mix structured bands and high-entropy noise so compressed frame spans many 24 KiB chunks
            if ((i & 3) == 0) {
                rawPixels[i] = 0xFF00_0000 | rng.nextInt(0x100_0000);
            } else {
                rawPixels[i] = 0xFF00_0000 | ((i * 0x9E37_79B1) & 0x00FF_FFFF);
            }
        }
        src.blitXrgb32(0, 0, w, h, rawPixels);

        int tilesX = (w + 31) / 32;
        int tilesY = (h + 31) / 32;
        int[] refPixels = new int[w * h];
        long[] refHashes = new long[tilesX * tilesY];
        boolean[] refValid = new boolean[tilesX * tilesY];

        int[] snap = src.snapshotPixelsForStream(null, null);
        ScreenT4StreamCodec.EncodedFrame kf = ScreenT4StreamCodec
            .encodeFrame(snap, w, h, null, refPixels, refHashes, refValid, true, false, Integer.MAX_VALUE, null);
        assertNotNull(kf);
        List<PacketScreenT4StreamChunk> chunks = ScreenT4StreamCodec.sliceToChunks(10, 64, -5, 1, 1, kf);
        assertTrue("1920x1200 high-entropy keyframe must slice into multiple MTU chunks", chunks.size() > 10);

        for (int i = 0; i < chunks.size(); i++) {
            PacketScreenT4StreamChunk c = chunks.get(i);
            assertTrue(c.isValid());
            assertTrue("Chunk payload must be <= 24 KiB", c.getPayload().length <= ScreenT4StreamCodec.MAX_CHUNK_PAYLOAD_BYTES);
            assertEquals(i, c.getChunkIdx());
            assertEquals(chunks.size(), c.getChunkCount());
            assertEquals(i == chunks.size() - 1, c.isEndOfFrame());
            // Also verify Netty ByteBuf round-trip for every chunk
            ByteBuf bb = Unpooled.buffer();
            c.toBytes(bb);
            PacketScreenT4StreamChunk decoded = new PacketScreenT4StreamChunk();
            decoded.fromBytes(bb);
            assertTrue(decoded.isValid());
            assertEquals(c.getChunkIdx(), decoded.getChunkIdx());
            assertTrue(Arrays.equals(c.getPayload(), decoded.getPayload()));
        }

        // Reassemble out-of-order and confirm tear-free commit (dst stays untouched until final chunk!)
        List<PacketScreenT4StreamChunk> shuffled = new ArrayList<PacketScreenT4StreamChunk>(chunks);
        Collections.reverse(shuffled);
        ScreenT4StreamCodec.FrameReassembler reassembler = new ScreenT4StreamCodec.FrameReassembler();
        long t0 = 1_000_000_000L;
        dst.clear(0x000000);
        for (int i = 0; i < shuffled.size() - 1; i++) {
            ScreenT4StreamCodec.ReassemblyOutcome out = reassembler.onChunk(dst, shuffled.get(i), t0 + i * 1_000_000L);
            assertEquals(ScreenT4StreamCodec.ReassemblyOutcome.ACTION_NONE, out.action);
            // Tear-free check: target pixel must NOT have been partially updated yet!
            assertEquals(0x000000, dst.getPixel(0, 0));
            assertEquals(0x000000, dst.getPixel(w - 1, h - 1));
        }

        // Final chunk triggers atomic commit!
        ScreenT4StreamCodec.ReassemblyOutcome finalOut = reassembler
            .onChunk(dst, shuffled.get(shuffled.size() - 1), t0 + 50_000_000L);
        assertEquals(ScreenT4StreamCodec.ReassemblyOutcome.ACTION_ACK_FRAME, finalOut.action);
        assertNotNull(finalOut.decodeResult);
        assertTrue(finalOut.decodeResult.valid);
        assertEquals(0, finalOut.decodeResult.dirtyMinY);
        assertEquals(h - 1, finalOut.decodeResult.dirtyMaxY);
        assertBuffersExactEqual(src, dst);
        System.out.println(
            "[StreamV3] 1920x1200 high-entropy keyframe: " + kf.compressedPayload.length + " B across " + chunks.size()
                + " MTU chunks (max " + ScreenT4StreamCodec.MAX_CHUNK_PAYLOAD_BYTES + " B/chunk)");
    }

    // -------------------------------------------------------------------------
    // 3. Lag Coalescing (Latest-Frame-Wins) & GUI vs Passive Throttling
    // -------------------------------------------------------------------------

    @Test
    public void testLagCoalescingLatestFrameWinsAndGuiVsPassiveThrottling() throws Exception {
        final Map<UUID, List<PacketScreenT4StreamChunk>> sentByPlayer = new ConcurrentHashMap<UUID, List<PacketScreenT4StreamChunk>>();
        TestStreamScreen screen = createHeadlessScreen(256, 256, sentByPlayer, null);
        DummyServerWorld world = (DummyServerWorld) screen.getWorldObj();

        DummyPlayerMP guiPlayer = createDummyPlayer(world, "GuiUser", 0.5D, 64.5D, 3.0D);
        DummyPlayerMP passiveClose = createDummyPlayer(world, "PassiveClose", 0.5D, 64.5D, 12.0D);
        DummyPlayerMP passiveFar = createDummyPlayer(world, "PassiveFar", 0.5D, 64.5D, 48.0D);
        world.playerEntities.add(guiPlayer);
        world.playerEntities.add(passiveClose);
        world.playerEntities.add(passiveFar);

        // Opt all 3 into Stream V3
        screen.handleClientStreamAck(
            guiPlayer,
            0,
            0,
            (byte) (PacketScreenT4StreamAck.FLAG_STREAM_V3 | PacketScreenT4StreamAck.FLAG_GUI_OPEN
                | PacketScreenT4StreamAck.FLAG_WANT_KEYFRAME),
            0);
        screen.handleClientStreamAck(
            passiveClose,
            0,
            0,
            (byte) (PacketScreenT4StreamAck.FLAG_STREAM_V3 | PacketScreenT4StreamAck.FLAG_WANT_KEYFRAME),
            0);
        screen.handleClientStreamAck(
            passiveFar,
            0,
            0,
            (byte) (PacketScreenT4StreamAck.FLAG_STREAM_V3 | PacketScreenT4StreamAck.FLAG_WANT_KEYFRAME),
            0);

        ScreenT4ClientStream guiStream = screen.getClientStreamForTest(guiPlayer.getUniqueID());
        ScreenT4ClientStream closeStream = screen.getClientStreamForTest(passiveClose.getUniqueID());
        ScreenT4ClientStream farStream = screen.getClientStreamForTest(passiveFar.getUniqueID());
        assertNotNull(guiStream);
        assertNotNull(closeStream);
        assertNotNull(farStream);

        assertEquals(ScreenT4ClientStream.GUI_MIN_INTERVAL_TICKS, guiStream.getMinIntervalTicks(9.0D));
        assertEquals(ScreenT4ClientStream.PASSIVE_CLOSE_INTERVAL_TICKS, closeStream.getMinIntervalTicks(144.0D));
        assertEquals(ScreenT4ClientStream.PASSIVE_FAR_INTERVAL_TICKS, farStream.getMinIntervalTicks(48.0D * 48.0D));
        assertEquals(ScreenT4ClientStream.GUI_MAX_CHUNKS_PER_TICK_STD, guiStream.getMaxChunksPerTick(false));
        assertEquals(ScreenT4ClientStream.GUI_MAX_CHUNKS_PER_TICK_TURBO, guiStream.getMaxChunksPerTick(true));
        assertEquals(ScreenT4ClientStream.PASSIVE_MAX_CHUNKS_PER_TICK, closeStream.getMaxChunksPerTick(true));

        // Initial keyframe delivery & ACK for all 3 players
        screen.getBuffer()
            .clear(0x112233);
        ScreenT4Buffer guiClientBuf = new ScreenT4Buffer(256, 256);
        ScreenT4Buffer closeClientBuf = new ScreenT4Buffer(256, 256);
        ScreenT4Buffer farClientBuf = new ScreenT4Buffer(256, 256);
        ScreenT4StreamCodec.FrameReassembler guiReasm = new ScreenT4StreamCodec.FrameReassembler();
        ScreenT4StreamCodec.FrameReassembler closeReasm = new ScreenT4StreamCodec.FrameReassembler();
        ScreenT4StreamCodec.FrameReassembler farReasm = new ScreenT4StreamCodec.FrameReassembler();

        pumpUntilIdle(screen, world, 1);
        deliverAndAck(screen, guiPlayer, sentByPlayer, guiClientBuf, guiReasm, true);
        deliverAndAck(screen, passiveClose, sentByPlayer, closeClientBuf, closeReasm, false);
        deliverAndAck(screen, passiveFar, sentByPlayer, farClientBuf, farReasm, false);
        assertBuffersExactEqual(screen.getBuffer(), guiClientBuf);
        assertBuffersExactEqual(screen.getBuffer(), closeClientBuf);
        assertBuffersExactEqual(screen.getBuffer(), farClientBuf);

        // Now draw 10 rapid frames WITHOUT ACKing passiveClose (testing latest-frame-wins window cap <= 1!)
        int guiFramesApplied = 0;
        for (int f = 1; f <= 10; f++) {
            int color = (f * 0x11) | ((f * 0x22) << 8) | ((f * 0x09) << 16);
            screen.getBuffer()
                .fillRect(0, 0, 64, 64, color);
            world.tick++;
            screen.updateEntity();
            waitAllIdle(guiStream, closeStream, farStream);
            world.tick++;
            screen.updateEntity();

            // GUI player ACKs promptly every frame -> should stay responsive!
            if (deliverAndAck(screen, guiPlayer, sentByPlayer, guiClientBuf, guiReasm, true) > 0) {
                guiFramesApplied++;
            }
            // Passive watcher does NOT ACK -> inFlightFrames must NEVER exceed 1!
            assertTrue(
                "Passive watcher inFlightFrames must be capped <= 1, got " + closeStream.getInFlightFrames(),
                closeStream.getInFlightFrames() <= ScreenT4ClientStream.PASSIVE_MAX_IN_FLIGHT_FRAMES);
        }
        assertTrue("GUI player should receive >= 8 frames across 10 mutations, got " + guiFramesApplied, guiFramesApplied >= 8);
        assertBuffersExactEqual(screen.getBuffer(), guiClientBuf);

        // Now passiveClose finally ACKs its single in-flight frame -> next encode coalesces all
        // skipped intermediate frames into ONE latest-frame-wins update matching frame #10!
        int passiveBefore = sentByPlayer.getOrDefault(passiveClose.getUniqueID(), Collections.<PacketScreenT4StreamChunk>emptyList())
            .size();
        deliverAndAck(screen, passiveClose, sentByPlayer, closeClientBuf, closeReasm, false);
        world.tick += 10;
        pumpUntilIdle(screen, world, 1);
        deliverAndAck(screen, passiveClose, sentByPlayer, closeClientBuf, closeReasm, false);
        assertBuffersExactEqual(screen.getBuffer(), closeClientBuf);
        assertTrue(
            "Lagging passive viewer should have received far fewer chunks than 10 frames (got " + passiveBefore + ")",
            passiveBefore <= 2);
    }

    // -------------------------------------------------------------------------
    // 4. Packet-Drop / Seq-Gap / Epoch-Bump / Incomplete Timeout / Stale ACK Recovery
    // -------------------------------------------------------------------------

    @Test
    public void testPacketDropSeqGapTimeoutAndStaleAckRecovery() throws Exception {
        final int w = 128;
        final int h = 128;
        ScreenT4Buffer src = new ScreenT4Buffer(w, h);
        ScreenT4Buffer dst = new ScreenT4Buffer(w, h);
        int tiles = (w / 32) * (h / 32);
        int[] refPixels = new int[w * h];
        long[] refHashes = new long[tiles];
        boolean[] refValid = new boolean[tiles];

        src.clear(0x224466);
        ScreenT4StreamCodec.EncodedFrame f1 = ScreenT4StreamCodec.encodeFrame(
            src.snapshotPixelsForStream(null, null),
            w,
            h,
            null,
            refPixels,
            refHashes,
            refValid,
            true,
            false,
            Integer.MAX_VALUE,
            null);
        List<PacketScreenT4StreamChunk> c1 = ScreenT4StreamCodec.sliceToChunks(0, 64, 0, 1, 1, f1);

        ScreenT4StreamCodec.FrameReassembler reasm = new ScreenT4StreamCodec.FrameReassembler();
        long now = 1_000_000_000L;
        assertEquals(
            ScreenT4StreamCodec.ReassemblyOutcome.ACTION_ACK_FRAME,
            reasm.onChunk(dst, c1.get(0), now).action);

        // Frame 2 is dropped; Frame 3 (non-keyframe) arrives -> sequence gap MUST trigger ACTION_WANT_KEYFRAME!
        src.fillRect(0, 0, 32, 32, 0xFFAA00);
        long[] dirtyAll = new long[] { -1L };
        ScreenT4StreamCodec.EncodedFrame f3 = ScreenT4StreamCodec.encodeFrame(
            src.snapshotPixelsForStream(null, null),
            w,
            h,
            dirtyAll,
            refPixels,
            refHashes,
            refValid,
            false,
            false,
            Integer.MAX_VALUE,
            null);
        List<PacketScreenT4StreamChunk> c3 = ScreenT4StreamCodec.sliceToChunks(0, 64, 0, 1, 3, f3);
        ScreenT4StreamCodec.ReassemblyOutcome gapOut = reasm.onChunk(dst, c3.get(0), now + 10_000_000L);
        assertEquals("Sequence gap must request keyframe", ScreenT4StreamCodec.ReassemblyOutcome.ACTION_WANT_KEYFRAME, gapOut.action);

        // Stale epoch (< activeEpoch) is silently discarded
        PacketScreenT4StreamChunk staleChunk = new PacketScreenT4StreamChunk(
            0,
            64,
            0,
            0,
            1,
            w,
            h,
            0,
            1,
            (byte) (PacketScreenT4StreamChunk.FLAG_KEYFRAME | PacketScreenT4StreamChunk.FLAG_END_OF_FRAME),
            f1.compressedPayload);
        assertEquals(
            ScreenT4StreamCodec.ReassemblyOutcome.ACTION_NONE,
            reasm.onChunk(dst, staleChunk, now + 20_000_000L).action);

        // New epoch non-keyframe -> triggers ACTION_WANT_KEYFRAME
        List<PacketScreenT4StreamChunk> newEpochP = ScreenT4StreamCodec.sliceToChunks(0, 64, 0, 2, 1, f3);
        assertEquals(
            ScreenT4StreamCodec.ReassemblyOutcome.ACTION_WANT_KEYFRAME,
            reasm.onChunk(dst, newEpochP.get(0), now + 400_000_000L).action);

        // New epoch keyframe recovers cleanly!
        ScreenT4StreamCodec.EncodedFrame fRecover = ScreenT4StreamCodec.encodeFrame(
            src.snapshotPixelsForStream(null, null),
            w,
            h,
            null,
            refPixels,
            refHashes,
            refValid,
            true,
            false,
            Integer.MAX_VALUE,
            null);
        List<PacketScreenT4StreamChunk> cRecover = ScreenT4StreamCodec.sliceToChunks(0, 64, 0, 2, 1, fRecover);
        assertEquals(
            ScreenT4StreamCodec.ReassemblyOutcome.ACTION_ACK_FRAME,
            reasm.onChunk(dst, cRecover.get(0), now + 450_000_000L).action);
        assertEquals(2, reasm.getActiveEpoch());
        assertBuffersExactEqual(src, dst);

        // Incomplete frame timeout (> 500 ms) -> discards partial chunk and requests keyframe!
        PacketScreenT4StreamChunk part0 = new PacketScreenT4StreamChunk(
            0,
            64,
            0,
            2,
            2,
            w,
            h,
            0,
            2,
            (byte) 0,
            new byte[] { 1, 2, 3, 4 });
        assertEquals(
            ScreenT4StreamCodec.ReassemblyOutcome.ACTION_NONE,
            reasm.onChunk(dst, part0, now + 500_000_000L).action);
        assertTrue(reasm.hasPendingIncompleteFrame());
        assertEquals(
            ScreenT4StreamCodec.ReassemblyOutcome.ACTION_NONE,
            reasm.checkIncompleteTimeout(now + 800_000_000L).action);
        assertEquals(
            ScreenT4StreamCodec.ReassemblyOutcome.ACTION_WANT_KEYFRAME,
            reasm.checkIncompleteTimeout(now + 1_100_000_000L).action);
        assertFalse(reasm.hasPendingIncompleteFrame());

        // Server-side stale ACK recovery (> 1500 ms)
        ScreenT4ClientStream stream = new ScreenT4ClientStream(UUID.randomUUID(), 1, 1000L);
        ScreenT4Buffer srvBuf = new ScreenT4Buffer(128, 128);
        srvBuf.clear(0x336699);
        assertTrue(stream.tryScheduleEncode(srvBuf, 0, 64, 0, 1L, 1000L, 4.0D, false));
        waitAllIdle(stream);
        while (stream.pollReadyChunk(2000L) != null) {
            // Drain all outbound chunks
        }
        assertEquals(1, stream.getInFlightFrames());
        assertFalse("Should not timeout before 1500 ms", stream.checkStaleAckTimeout(2000L + 1_000_000_000L));
        assertTrue("Must recover stale ACK after > 1500 ms", stream.checkStaleAckTimeout(2000L + 1_600_000_000L));
        assertEquals(0, stream.getInFlightFrames());
        assertTrue("Stale ACK recovery must schedule keyframe", stream.isKeyframeRequired());
        stream.closeAndRelease();
    }

    // -------------------------------------------------------------------------
    // 5. Multiblock Resize / Split Epoch Reset & Viewer Eviction Memory Free
    // -------------------------------------------------------------------------

    @Test
    public void testMultiblockResizeSplitEpochResetAndViewerRefBufferCleanup() throws Exception {
        final Map<UUID, List<PacketScreenT4StreamChunk>> sentByPlayer = new ConcurrentHashMap<UUID, List<PacketScreenT4StreamChunk>>();
        TestStreamScreen screen = createHeadlessScreen(256, 256, sentByPlayer, null);
        DummyServerWorld world = (DummyServerWorld) screen.getWorldObj();
        DummyPlayerMP player = createDummyPlayer(world, "Builder", 0.5D, 64.5D, 2.0D);
        world.playerEntities.add(player);

        screen.handleClientStreamAck(
            player,
            0,
            0,
            (byte) (PacketScreenT4StreamAck.FLAG_STREAM_V3 | PacketScreenT4StreamAck.FLAG_GUI_OPEN
                | PacketScreenT4StreamAck.FLAG_WANT_KEYFRAME),
            0);
        ScreenT4ClientStream stream = screen.getClientStreamForTest(player.getUniqueID());
        assertNotNull(stream);
        int initialEpoch = stream.getStreamEpoch();

        pumpUntilIdle(screen, world, 1);
        assertTrue("Reference buffer should be allocated lazily on encode", stream.hasAllocatedReferenceBuffer());

        // Resolution change bumps streamEpoch and requires keyframe!
        screen.handlePlayerControl(player, PacketScreenT4Control.ACTION_SET_RESOLUTION, 320, 240);
        assertTrue("Resolution change must bump streamEpoch", stream.getStreamEpoch() > initialEpoch);
        assertTrue("Resolution change must flag keyframeRequired", stream.isKeyframeRequired());

        // Moving player out of 64-block view range evicts stream and frees refPixels immediately!
        player.posZ = 80.0D;
        world.tick++;
        screen.updateEntity();
        assertEquals("Departed viewer must be evicted from clientStreams", 0, screen.getActiveClientStreamCount());
        assertTrue(stream.isClosed());
        assertFalse("refPixels must be freed on eviction", stream.hasAllocatedReferenceBuffer());

        // Re-enter range, re-opt-in, then test multiblock break/split resets streams cleanly
        player.posZ = 2.0D;
        screen.handleClientStreamAck(
            player,
            0,
            0,
            (byte) (PacketScreenT4StreamAck.FLAG_STREAM_V3 | PacketScreenT4StreamAck.FLAG_WANT_KEYFRAME),
            0);
        ScreenT4ClientStream stream2 = screen.getClientStreamForTest(player.getUniqueID());
        assertNotNull(stream2);
        assertTrue("Re-created stream must have strictly higher epoch", stream2.getStreamEpoch() > stream.getStreamEpoch());

        screen.onBlockBroken();
        assertEquals("Block break/split must clear clientStreams", 0, screen.getActiveClientStreamCount());
        assertTrue(stream2.isClosed());
    }

    // -------------------------------------------------------------------------
    // 6. Dirty-Band (dirtyMinY..dirtyMaxY) & copyBandRgbaAndClearDirty Accuracy
    // -------------------------------------------------------------------------

    @Test
    public void testDirtyBandBoundsAndSingleCallRgbaCopy() {
        ScreenT4Buffer buf = new ScreenT4Buffer(128, 128);
        ByteBuffer full = ByteBuffer.allocateDirect(128 * 128 * 4)
            .order(ByteOrder.LITTLE_ENDIAN);
        assertTrue(buf.copyFullFrameRgbaAndClearDirty(full, new int[3]));
        assertFalse(buf.hasDirtyTiles());

        int[] bounds = new int[2];
        assertFalse(buf.getDirtyBandBounds(bounds));

        // Draw strictly in scanlines [40..69]
        buf.fillRect(10, 40, 20, 30, 0x123456);
        assertTrue(buf.getDirtyBandBounds(bounds));
        // Tile-aligned dirty expansion covers tiles overlapping [40..69] -> tile row 1 (32..63) & tile row 2 (64..95)
        assertTrue("dirtyMinY should be <= 40", bounds[0] <= 40);
        assertTrue("dirtyMaxY should be >= 69", bounds[1] >= 69);

        int[] meta5 = new int[5];
        ByteBuffer bandBuf = ByteBuffer.allocateDirect(128 * 128 * 4)
            .order(ByteOrder.LITTLE_ENDIAN);
        assertTrue(buf.copyDirtyBandRgbaAndClearDirty(bandBuf, meta5));
        assertEquals(128, meta5[0]);
        assertEquals(128, meta5[1]);
        assertEquals(bounds[0], meta5[3]);
        assertEquals(bounds[1], meta5[4]);
        int bandH = meta5[4] - meta5[3] + 1;
        assertEquals(128 * bandH * 4, bandBuf.remaining());
        assertFalse("Dirty tiles must be cleared atomically", buf.hasDirtyTiles());
        assertFalse("Dirty band must be reset atomically", buf.getDirtyBandBounds(bounds));

        // Verify exact RGBA byte order at pixel (10, 40) inside the packed band!
        int relRow = 40 - meta5[3];
        int off = (relRow * 128 + 10) * 4;
        assertEquals(0x12, bandBuf.get(off) & 0xFF);
        assertEquals(0x34, bandBuf.get(off + 1) & 0xFF);
        assertEquals(0x56, bandBuf.get(off + 2) & 0xFF);
        assertEquals(0xFF, bandBuf.get(off + 3) & 0xFF);

        // Also test explicit copyBandRgbaAndClearDirty(minY, maxY, dst)
        buf.setPixel(5, 100, 0xAABBCC);
        assertTrue(buf.copyBandRgbaAndClearDirty(96, 127, bandBuf));
        assertEquals(128 * 32 * 4, bandBuf.remaining());
        int off2 = ((100 - 96) * 128 + 5) * 4;
        assertEquals(0xAA, bandBuf.get(off2) & 0xFF);
        assertEquals(0xBB, bandBuf.get(off2 + 1) & 0xFF);
        assertEquals(0xCC, bandBuf.get(off2 + 2) & 0xFF);
        assertEquals(0xFF, bandBuf.get(off2 + 3) & 0xFF);
        assertFalse(buf.hasDirtyTiles());
    }

    // -------------------------------------------------------------------------
    // 7. Anti-DoS Malformed Packet & Decoder Rejection (Zero Partial Mutation!)
    // -------------------------------------------------------------------------

    @Test
    public void testAntiDosMalformedPacketsAndZeroPartialMutation() {
        // A. PacketScreenT4StreamChunk.fromBytes rejects oversized payloadLen BEFORE allocating
        ByteBuf oversized = Unpooled.buffer();
        oversized.writeInt(0);
        oversized.writeInt(64);
        oversized.writeInt(0);
        oversized.writeInt(1); // epoch
        oversized.writeInt(1); // seq
        oversized.writeShort(128);
        oversized.writeShort(128);
        oversized.writeShort(0);
        oversized.writeShort(1);
        oversized.writeByte(PacketScreenT4StreamChunk.FLAG_KEYFRAME);
        oversized.writeInt(Integer.MAX_VALUE); // malicious 2 GiB length!
        PacketScreenT4StreamChunk pOversized = new PacketScreenT4StreamChunk();
        pOversized.fromBytes(oversized);
        assertFalse("Must reject oversized payloadLen without OOM", pOversized.isValid());
        assertEquals(0, pOversized.getPayload().length);

        // B. Invalid resolution (0x0 and 4096x4096) & chunkIdx >= chunkCount
        ByteBuf badRes = Unpooled.buffer();
        badRes.writeInt(0);
        badRes.writeInt(64);
        badRes.writeInt(0);
        badRes.writeInt(1);
        badRes.writeInt(1);
        badRes.writeShort(4096);
        badRes.writeShort(4096);
        badRes.writeShort(0);
        badRes.writeShort(1);
        badRes.writeByte(PacketScreenT4StreamChunk.FLAG_KEYFRAME);
        badRes.writeInt(4);
        badRes.writeBytes(new byte[] { 1, 2, 3, 4 });
        PacketScreenT4StreamChunk pBadRes = new PacketScreenT4StreamChunk();
        pBadRes.fromBytes(badRes);
        assertFalse("Must reject out-of-bounds resolution", pBadRes.isValid());

        ByteBuf badIdx = Unpooled.buffer();
        badIdx.writeInt(0);
        badIdx.writeInt(64);
        badIdx.writeInt(0);
        badIdx.writeInt(1);
        badIdx.writeInt(1);
        badIdx.writeShort(128);
        badIdx.writeShort(128);
        badIdx.writeShort(2); // chunkIdx == chunkCount!
        badIdx.writeShort(2);
        badIdx.writeByte(0);
        badIdx.writeInt(4);
        badIdx.writeBytes(new byte[] { 1, 2, 3, 4 });
        PacketScreenT4StreamChunk pBadIdx = new PacketScreenT4StreamChunk();
        pBadIdx.fromBytes(badIdx);
        assertFalse("Must reject chunkIdx >= chunkCount", pBadIdx.isValid());

        // C. Decoder rejects invalid magic, bad OP_COPY_RECT bounds, bad palette idx, and zip bomb
        // WITH ZERO PARTIAL MUTATION of target buffer!
        ScreenT4Buffer target = new ScreenT4Buffer(128, 128);
        target.clear(0x112233);

        // Stream with 1 valid OP_SOLID_TILE followed by 1 out-of-bounds OP_COPY_RECT -> must reject WHOLE frame!
        byte[] maliciousRaw = new byte[5 + 6 + 13];
        maliciousRaw[0] = ScreenT4StreamCodec.STREAM_MAGIC;
        maliciousRaw[1] = ScreenT4StreamCodec.STREAM_VERSION;
        maliciousRaw[2] = 0;
        maliciousRaw[3] = 0;
        maliciousRaw[4] = 2; // 2 ops
        // Op 1: valid solid tile at (0,0) = 0xFF0000
        maliciousRaw[5] = (byte) ScreenT4StreamCodec.OP_SOLID_TILE;
        maliciousRaw[6] = 0;
        maliciousRaw[7] = 0;
        maliciousRaw[8] = (byte) 0xFF;
        maliciousRaw[9] = 0;
        maliciousRaw[10] = 0;
        // Op 2: out-of-bounds COPY_RECT (dx + w > 128)
        maliciousRaw[11] = (byte) ScreenT4StreamCodec.OP_COPY_RECT;
        maliciousRaw[12] = 0;
        maliciousRaw[13] = 0; // sx=0
        maliciousRaw[14] = 0;
        maliciousRaw[15] = 0; // sy=0
        maliciousRaw[16] = 0;
        maliciousRaw[17] = 64; // rw=64
        maliciousRaw[18] = 0;
        maliciousRaw[19] = 64; // rh=64
        maliciousRaw[20] = 0;
        maliciousRaw[21] = 100; // dx=100 -> 100 + 64 = 164 > 128!
        maliciousRaw[22] = 0;
        maliciousRaw[23] = 0; // dy=0

        byte[] compMalicious = deflateRaw(maliciousRaw);
        ScreenT4StreamCodec.DecodeResult resMal = ScreenT4StreamCodec.decodeAndApply(target, 128, 128, compMalicious);
        assertFalse("Out-of-bounds OP_COPY_RECT must be rejected", resMal.valid);
        assertEquals("Pass-1 validator must guarantee zero partial mutation!", 0x112233, target.getPixel(0, 0));

        // Corrupt zlib stream
        assertFalse(ScreenT4StreamCodec.decodeAndApply(target, 128, 128, new byte[] { 0x78, 0x01, 0x00, 0x05 }).valid);

        // Zip bomb (> 8 MiB inflated zeros) -> must be rejected safely!
        byte[] bombZeros = new byte[ScreenT4StreamCodec.MAX_INFLATED_FRAME_BYTES + 65536];
        byte[] compBomb = deflateRaw(bombZeros);
        assertTrue("Zip bomb should compress tiny", compBomb.length < 64 * 1024);
        assertFalse(
            "Zip bomb exceeding MAX_INFLATED_FRAME_BYTES must be rejected",
            ScreenT4StreamCodec.decodeAndApply(target, 128, 128, compBomb).valid);

        // PacketScreenT4StreamAck short buffer rejection
        PacketScreenT4StreamAck shortAck = new PacketScreenT4StreamAck();
        shortAck.fromBytes(Unpooled.wrappedBuffer(new byte[10]));
        assertFalse(shortAck.isValid());
    }

    // -------------------------------------------------------------------------
    // 8. Heterogeneous Viewers (Stream V3 + Legacy PacketScreenT4Tile Simultaneously)
    // -------------------------------------------------------------------------

    @Test
    public void testHeterogeneousStreamV3AndLegacyViewersZeroMissedTiles() throws Exception {
        final Map<UUID, List<PacketScreenT4StreamChunk>> streamSent = new ConcurrentHashMap<UUID, List<PacketScreenT4StreamChunk>>();
        final Map<UUID, List<PacketScreenT4Tile>> legacySent = new ConcurrentHashMap<UUID, List<PacketScreenT4Tile>>();
        TestStreamScreen screen = createHeadlessScreen(128, 128, streamSent, legacySent);
        DummyServerWorld world = (DummyServerWorld) screen.getWorldObj();

        DummyPlayerMP v3Player = createDummyPlayer(world, "ModernV3", 0.5D, 64.5D, 2.0D);
        DummyPlayerMP legacyPlayer = createDummyPlayer(world, "LegacyTest", 0.5D, 64.5D, 4.0D);
        world.playerEntities.add(v3Player);
        world.playerEntities.add(legacyPlayer);

        // Only v3Player opts into Stream V3
        screen.handleClientStreamAck(
            v3Player,
            0,
            0,
            (byte) (PacketScreenT4StreamAck.FLAG_STREAM_V3 | PacketScreenT4StreamAck.FLAG_GUI_OPEN
                | PacketScreenT4StreamAck.FLAG_WANT_KEYFRAME),
            0);

        screen.getBuffer()
            .fillRect(0, 0, 128, 128, 0x203040);
        screen.getBuffer()
            .fillRect(32, 32, 64, 64, 0xEE5511);

        ScreenT4Buffer v3Buf = new ScreenT4Buffer(128, 128);
        ScreenT4Buffer legacyBuf = new ScreenT4Buffer(128, 128);
        ScreenT4StreamCodec.FrameReassembler v3Reasm = new ScreenT4StreamCodec.FrameReassembler();

        pumpUntilIdle(screen, world, 2);
        deliverAndAck(screen, v3Player, streamSent, v3Buf, v3Reasm, true);

        List<PacketScreenT4Tile> legPkts = legacySent.get(legacyPlayer.getUniqueID());
        assertNotNull("Legacy player must receive PacketScreenT4Tile", legPkts);
        assertFalse(legPkts.isEmpty());
        for (int i = 0; i < legPkts.size(); i++) {
            PacketScreenT4Tile p = legPkts.get(i);
            assertTrue(legacyBuf.decodeAndApplyPacket(p.getWidth(), p.getHeight(), p.getPayload(), null) >= 0);
        }
        assertNullOrEmpty(legacySent.get(v3Player.getUniqueID()));
        assertNullOrEmpty(streamSent.get(legacyPlayer.getUniqueID()));
        assertBuffersExactEqual(screen.getBuffer(), v3Buf);
        assertBuffersExactEqual(screen.getBuffer(), legacyBuf);

        // Now mutate a single tile and verify BOTH heterogeneous viewers get the exact update!
        screen.getBuffer()
            .fillRect(96, 96, 32, 32, 0x00FF88);
        legPkts.clear();
        world.tick++;
        pumpUntilIdle(screen, world, 2);
        deliverAndAck(screen, v3Player, streamSent, v3Buf, v3Reasm, true);
        for (int i = 0; i < legPkts.size(); i++) {
            PacketScreenT4Tile p = legPkts.get(i);
            assertTrue(legacyBuf.decodeAndApplyPacket(p.getWidth(), p.getHeight(), p.getPayload(), null) >= 0);
        }
        assertBuffersExactEqual(screen.getBuffer(), v3Buf);
        assertBuffersExactEqual(screen.getBuffer(), legacyBuf);
    }

    // -------------------------------------------------------------------------
    // 9. Concurrent Multi-Client Stress Test + Executor Shutdown & Re-Init
    // -------------------------------------------------------------------------

    @Test
    public void testConcurrentMultiClientStressAndExecutorShutdownReinit() throws Exception {
        final Map<UUID, List<PacketScreenT4StreamChunk>> sent = new ConcurrentHashMap<UUID, List<PacketScreenT4StreamChunk>>();
        final TestStreamScreen screen = createHeadlessScreen(320, 240, sent, null);
        screen.setTurboStreamingEnabled(true);
        final DummyServerWorld world = (DummyServerWorld) screen.getWorldObj();

        final int clientCount = 4;
        final List<DummyPlayerMP> players = new ArrayList<DummyPlayerMP>(clientCount);
        final List<ScreenT4Buffer> clientBufs = new ArrayList<ScreenT4Buffer>(clientCount);
        final List<ScreenT4StreamCodec.FrameReassembler> reasms = new ArrayList<ScreenT4StreamCodec.FrameReassembler>(
            clientCount);

        for (int i = 0; i < clientCount; i++) {
            DummyPlayerMP p = createDummyPlayer(world, "StressV3-" + i, 0.5D, 64.5D, 2.0D + i * 10.0D);
            players.add(p);
            world.playerEntities.add(p);
            clientBufs.add(new ScreenT4Buffer(320, 240));
            reasms.add(new ScreenT4StreamCodec.FrameReassembler());
            byte flags = (byte) (PacketScreenT4StreamAck.FLAG_STREAM_V3 | PacketScreenT4StreamAck.FLAG_WANT_KEYFRAME
                | ((i < 2) ? PacketScreenT4StreamAck.FLAG_GUI_OPEN : 0));
            screen.handleClientStreamAck(p, 0, 0, flags, 0);
        }

        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        final CountDownLatch stopWriters = new CountDownLatch(1);
        final AtomicInteger writerFrames = new AtomicInteger(0);

        Thread vmWriter = new Thread(new Runnable() {

            @Override
            public void run() {
                Random rng = new Random(0x57E55L);
                while (stopWriters.getCount() > 0 && failure.get() == null) {
                    try {
                        int rx = rng.nextInt(320 - 32);
                        int ry = rng.nextInt(240 - 32);
                        screen.getBuffer()
                            .fillRect(rx, ry, 32, 32, rng.nextInt(0x100_0000));
                        writerFrames.incrementAndGet();
                        Thread.yield();
                    } catch (Throwable t) {
                        failure.compareAndSet(null, t);
                    }
                }
            }
        }, "t4-stress-writer");
        vmWriter.start();

        // Run 40 server ticks concurrently with VM pixel mutations
        int totalFramesDecoded = 0;
        for (int t = 0; t < 40; t++) {
            world.tick += 2;
            screen.updateEntity();
            Thread.sleep(2L);
            for (int i = 0; i < clientCount; i++) {
                totalFramesDecoded += deliverAndAck(
                    screen,
                    players.get(i),
                    sent,
                    clientBufs.get(i),
                    reasms.get(i),
                    i < 2);
            }
        }

        stopWriters.countDown();
        vmWriter.join(2000L);
        assertEquals(null, failure.get());
        assertTrue("Writer should have produced concurrent mutations", writerFrames.get() > 0);
        assertTrue("Expected multiple decoded frames across 4 concurrent clients", totalFramesDecoded >= clientCount);

        // Settle final frame and verify all 4 clients converge bit-exact to the server buffer!
        for (int settle = 0; settle < 20; settle++) {
            world.tick += 8;
            pumpUntilIdle(screen, world, 1);
            for (int i = 0; i < clientCount; i++) {
                deliverAndAck(screen, players.get(i), sent, clientBufs.get(i), reasms.get(i), i < 2);
            }
        }
        for (int i = 0; i < clientCount; i++) {
            assertBuffersExactEqual(screen.getBuffer(), clientBufs.get(i));
        }

        // Verify clean executor shutdown & lazy re-creation (simulating integrated server stop -> restart)
        assertTrue(ScreenT4StreamExecutor.isRunning());
        ScreenT4StreamExecutor.shutdown();
        assertFalse(ScreenT4StreamExecutor.isRunning());

        final CountDownLatch reinitLatch = new CountDownLatch(1);
        assertTrue(ScreenT4StreamExecutor.submit(new Runnable() {

            @Override
            public void run() {
                reinitLatch.countDown();
            }
        }));
        assertTrue("Executor must lazily re-create after shutdown", reinitLatch.await(3L, TimeUnit.SECONDS));
        assertTrue(ScreenT4StreamExecutor.isRunning());
    }

    // -------------------------------------------------------------------------
    // 10. P1 Regression: Epoch Monotonicity, Eviction Re-Entry & Stale Keyframe Recovery
    // -------------------------------------------------------------------------

    @Test
    public void testP1EpochMonotonicityResizeEvictionReentryAndStaleKeyframeRecovery() throws Exception {
        final Map<UUID, List<PacketScreenT4StreamChunk>> sentByPlayer = new ConcurrentHashMap<UUID, List<PacketScreenT4StreamChunk>>();
        TestStreamScreen screen = createHeadlessScreen(256, 256, sentByPlayer, null);
        DummyServerWorld world = (DummyServerWorld) screen.getWorldObj();

        DummyPlayerMP playerA = createDummyPlayer(world, "ReentryPlayer", 0.5D, 64.5D, 2.0D);
        DummyPlayerMP playerB = createDummyPlayer(world, "StayingViewer", 0.5D, 64.5D, 4.0D);
        world.playerEntities.add(playerA);
        world.playerEntities.add(playerB);

        // Opt playerA & playerB into Stream V3 via initial hello WANT
        screen.handleClientStreamAck(
            playerA,
            0,
            0,
            (byte) (PacketScreenT4StreamAck.FLAG_STREAM_V3 | PacketScreenT4StreamAck.FLAG_WANT_KEYFRAME),
            0);
        screen.handleClientStreamAck(
            playerB,
            0,
            0,
            (byte) (PacketScreenT4StreamAck.FLAG_STREAM_V3 | PacketScreenT4StreamAck.FLAG_WANT_KEYFRAME),
            0);

        ScreenT4ClientStream streamA = screen.getClientStreamForTest(playerA.getUniqueID());
        assertNotNull(streamA);
        int epochAfterHello = streamA.getStreamEpoch();
        assertTrue(
            "Server counter must stay >= active stream epoch after hello",
            screen.getStreamEpochCounterForTest() >= epochAfterHello);

        ScreenT4Buffer clientBufA = new ScreenT4Buffer(256, 256);
        ScreenT4StreamCodec.FrameReassembler reasmA = new ScreenT4StreamCodec.FrameReassembler();
        screen.getBuffer()
            .clear(0x113355);
        pumpUntilIdle(screen, world, 1);
        assertEquals(1, deliverAndAck(screen, playerA, sentByPlayer, clientBufA, reasmA, false));
        assertEquals(epochAfterHello, reasmA.getActiveEpoch());

        // Single resolution change must bump epoch ONCE (no double-bump in tryScheduleEncode!)
        screen.handlePlayerControl(playerA, PacketScreenT4Control.ACTION_SET_RESOLUTION, 320, 240);
        int epochAfterResize = streamA.getStreamEpoch();
        assertTrue("Resize must bump streamEpoch", epochAfterResize > epochAfterHello);
        assertEquals(
            "Server streamEpochCounter must match bumped epoch",
            epochAfterResize,
            screen.getStreamEpochCounterForTest());
        pumpUntilIdle(screen, world, 1);
        assertEquals(
            "tryScheduleEncode must NOT double-bump epoch after bumpEpochForKeyframe synced resGen",
            epochAfterResize,
            streamA.getStreamEpoch());
        assertEquals(1, deliverAndAck(screen, playerA, sentByPlayer, clientBufA, reasmA, false));
        assertEquals(epochAfterResize, reasmA.getActiveEpoch());

        // Direct buffer resize (bypassing onResolutionChanged) bumps epoch in tryScheduleEncode;
        // server must sync streamEpochCounter with that advance too!
        screen.getBuffer()
            .setResolution(160, 120);
        screen.getBuffer()
            .fillRect(0, 0, 160, 120, 0x336699);
        pumpUntilIdle(screen, world, 1);
        int epochAfterAutoResize = streamA.getStreamEpoch();
        assertTrue("Auto resolution mismatch must bump streamEpoch", epochAfterAutoResize > epochAfterResize);
        assertTrue(
            "Server streamEpochCounter must track tryScheduleEncode epoch advance",
            screen.getStreamEpochCounterForTest() >= epochAfterAutoResize);
        assertEquals(1, deliverAndAck(screen, playerA, sentByPlayer, clientBufA, reasmA, false));
        assertEquals(epochAfterAutoResize, reasmA.getActiveEpoch());

        // Evict playerA (walks >64 blocks away while playerB remains in range), keeping client reasmA intact!
        playerA.posZ = 80.0D;
        world.tick++;
        screen.updateEntity();
        assertTrue("Departed playerA stream must be evicted & closed", streamA.isClosed());
        assertEquals(1, screen.getActiveClientStreamCount());

        // PlayerA walks back and opens GUI -> sends NON-WANT ACK carrying client's activeEpoch!
        playerA.posZ = 2.0D;
        int clientActiveBeforeReentry = reasmA.getActiveEpoch();
        screen.handleClientStreamAck(
            playerA,
            clientActiveBeforeReentry,
            reasmA.getLastAppliedSeq(),
            (byte) (PacketScreenT4StreamAck.FLAG_STREAM_V3 | PacketScreenT4StreamAck.FLAG_GUI_OPEN),
            0);

        ScreenT4ClientStream streamA2 = screen.getClientStreamForTest(playerA.getUniqueID());
        assertNotNull(streamA2);
        assertTrue(
            "Re-created stream epoch (" + streamA2.getStreamEpoch() + ") must be strictly > client activeEpoch ("
                + clientActiveBeforeReentry + ")",
            streamA2.getStreamEpoch() > clientActiveBeforeReentry);
        assertTrue(
            "Server streamEpochCounter must be >= re-created stream epoch",
            screen.getStreamEpochCounterForTest() >= streamA2.getStreamEpoch());

        // Server draws new content -> playerA must immediately receive and apply without freezing!
        screen.getBuffer()
            .fillRect(16, 16, 64, 64, 0xEEAA22);
        pumpUntilIdle(screen, world, 1);
        assertTrue(
            "Re-entered client must apply new keyframe immediately",
            deliverAndAck(screen, playerA, sentByPlayer, clientBufA, reasmA, true) >= 1);
        assertEquals(streamA2.getStreamEpoch(), reasmA.getActiveEpoch());
        assertBuffersExactEqual(screen.getBuffer(), clientBufA);

        // Defense-in-depth in FrameReassembler: stale-epoch keyframe (< activeEpoch) returns WANT_KEYFRAME
        // carrying activeEpoch (rate-limited to >= 250 ms), while non-keyframe stale chunks return NONE.
        final int w = 128;
        final int h = 128;
        ScreenT4Buffer src = new ScreenT4Buffer(w, h);
        ScreenT4Buffer dst = new ScreenT4Buffer(w, h);
        src.clear(0x445566);
        int tiles = (w / 32) * (h / 32);
        ScreenT4StreamCodec.EncodedFrame kf = ScreenT4StreamCodec.encodeFrame(
            src.snapshotPixelsForStream(null, null),
            w,
            h,
            null,
            new int[w * h],
            new long[tiles],
            new boolean[tiles],
            true,
            false,
            Integer.MAX_VALUE,
            null);
        assertNotNull(kf);

        ScreenT4StreamCodec.FrameReassembler reasm = new ScreenT4StreamCodec.FrameReassembler();
        long t0 = 5_000_000_000L;
        List<PacketScreenT4StreamChunk> ep10 = ScreenT4StreamCodec.sliceToChunks(0, 64, 0, 10, 1, kf);
        assertEquals(
            ScreenT4StreamCodec.ReassemblyOutcome.ACTION_ACK_FRAME,
            reasm.onChunk(dst, ep10.get(0), t0).action);
        assertEquals(10, reasm.getActiveEpoch());

        // Stale non-keyframe chunk (epoch 3 < 10) -> silently returns NONE
        PacketScreenT4StreamChunk staleDelta = new PacketScreenT4StreamChunk(
            0,
            64,
            0,
            3,
            2,
            w,
            h,
            0,
            1,
            PacketScreenT4StreamChunk.FLAG_END_OF_FRAME,
            kf.compressedPayload);
        assertEquals(
            ScreenT4StreamCodec.ReassemblyOutcome.ACTION_NONE,
            reasm.onChunk(dst, staleDelta, t0 + 10_000_000L).action);

        // Stale keyframe chunk (epoch 3 < 10) -> MUST return ACTION_WANT_KEYFRAME carrying activeEpoch=10!
        List<PacketScreenT4StreamChunk> staleKf = ScreenT4StreamCodec.sliceToChunks(0, 64, 0, 3, 1, kf);
        ScreenT4StreamCodec.ReassemblyOutcome recoverOut = reasm.onChunk(dst, staleKf.get(0), t0 + 20_000_000L);
        assertEquals(ScreenT4StreamCodec.ReassemblyOutcome.ACTION_WANT_KEYFRAME, recoverOut.action);
        assertEquals("WANT_KEYFRAME must carry client activeEpoch", 10, recoverOut.streamEpoch);

        // Repeated stale keyframe within 250 ms cooldown -> suppressed (no ping-pong!)
        assertEquals(
            ScreenT4StreamCodec.ReassemblyOutcome.ACTION_NONE,
            reasm.onChunk(dst, staleKf.get(0), t0 + 100_000_000L).action);

        // After >= 250 ms cooldown -> requests WANT_KEYFRAME carrying activeEpoch=10 again
        ScreenT4StreamCodec.ReassemblyOutcome recoverOut2 = reasm.onChunk(dst, staleKf.get(0), t0 + 300_000_000L);
        assertEquals(ScreenT4StreamCodec.ReassemblyOutcome.ACTION_WANT_KEYFRAME, recoverOut2.action);
        assertEquals(10, recoverOut2.streamEpoch);

        // Fresh server with low streamEpochCounter receiving WANT_KEYFRAME(ackEpoch=10) immediately seeds >= 11!
        TestStreamScreen freshServer = createHeadlessScreen(w, h, sentByPlayer, null);
        DummyServerWorld freshWorld = (DummyServerWorld) freshServer.getWorldObj();
        DummyPlayerMP recoverPlayer = createDummyPlayer(freshWorld, "RecoverUser", 0.5D, 64.5D, 2.0D);
        freshWorld.playerEntities.add(recoverPlayer);
        freshServer.handleClientStreamAck(
            recoverPlayer,
            10,
            1,
            (byte) (PacketScreenT4StreamAck.FLAG_STREAM_V3 | PacketScreenT4StreamAck.FLAG_WANT_KEYFRAME),
            0);
        ScreenT4ClientStream recStream = freshServer.getClientStreamForTest(recoverPlayer.getUniqueID());
        assertNotNull(recStream);
        assertTrue("Server must seed epoch strictly > ackEpoch (10)", recStream.getStreamEpoch() > 10);

        // P3 anti-DoS guard: crafted ackEpoch = Integer.MAX_VALUE - 10 must not inflate streamEpochCounter!
        int counterBeforeCrafted = freshServer.getStreamEpochCounterForTest();
        DummyPlayerMP craftedPlayer = createDummyPlayer(freshWorld, "CraftedEpoch", 0.5D, 64.5D, 2.5D);
        freshWorld.playerEntities.add(craftedPlayer);
        freshServer.handleClientStreamAck(
            craftedPlayer,
            Integer.MAX_VALUE - 10,
            1,
            (byte) (PacketScreenT4StreamAck.FLAG_STREAM_V3 | PacketScreenT4StreamAck.FLAG_WANT_KEYFRAME),
            0);
        ScreenT4ClientStream craftedStream = freshServer.getClientStreamForTest(craftedPlayer.getUniqueID());
        assertNotNull(craftedStream);
        assertEquals(
            "Crafted Integer.MAX_VALUE - 10 ackEpoch must not inflate streamEpochCounter",
            counterBeforeCrafted + 1,
            freshServer.getStreamEpochCounterForTest());
        assertEquals(counterBeforeCrafted + 1, craftedStream.getStreamEpoch());

        // Int wrap guard: ackEpoch = Integer.MAX_VALUE must never wrap streamEpoch to <= 0
        DummyPlayerMP wrapPlayer = createDummyPlayer(freshWorld, "WrapGuard", 0.5D, 64.5D, 3.0D);
        freshWorld.playerEntities.add(wrapPlayer);
        freshServer.handleClientStreamAck(
            wrapPlayer,
            Integer.MAX_VALUE,
            1,
            (byte) (PacketScreenT4StreamAck.FLAG_STREAM_V3 | PacketScreenT4StreamAck.FLAG_WANT_KEYFRAME),
            0);
        ScreenT4ClientStream wrapStream = freshServer.getClientStreamForTest(wrapPlayer.getUniqueID());
        assertNotNull(wrapStream);
        assertTrue("Epoch must remain strictly positive on Integer.MAX_VALUE ack", wrapStream.getStreamEpoch() > 0);
        assertEquals(counterBeforeCrafted + 2, freshServer.getStreamEpochCounterForTest());
    }

    // -------------------------------------------------------------------------
    // 11. P2 Regression: Anti-DoS Rate Limit & Epoch Guard on FLAG_WANT_KEYFRAME
    // -------------------------------------------------------------------------

    @Test
    public void testP2WantKeyframeFloodRateLimitAndEpochGuard() throws Exception {
        final Map<UUID, List<PacketScreenT4StreamChunk>> sentByPlayer = new ConcurrentHashMap<UUID, List<PacketScreenT4StreamChunk>>();
        TestStreamScreen screen = createHeadlessScreen(128, 128, sentByPlayer, null);
        DummyServerWorld world = (DummyServerWorld) screen.getWorldObj();
        DummyPlayerMP attacker = createDummyPlayer(world, "WantFlooder", 0.5D, 64.5D, 2.0D);
        world.playerEntities.add(attacker);

        long t0 = 10_000_000_000L;
        byte wantFlags = (byte) (PacketScreenT4StreamAck.FLAG_STREAM_V3 | PacketScreenT4StreamAck.FLAG_WANT_KEYFRAME);

        // Initial hello creates stream with keyframeRequired = true
        screen.handleClientStreamAck(attacker, 0, 0, wantFlags, 0, t0);
        ScreenT4ClientStream stream = screen.getClientStreamForTest(attacker.getUniqueID());
        assertNotNull(stream);
        assertTrue(stream.isKeyframeRequired());
        int epoch0 = stream.getStreamEpoch();
        int counter0 = screen.getStreamEpochCounterForTest();

        // Flooding WANT(ackEpoch=0) and stale WANT(ackEpoch=epoch0-1) while keyframeRequired==true must be suppressed!
        for (int i = 0; i < 20; i++) {
            screen.handleClientStreamAck(attacker, 0, 0, wantFlags, 0, t0 + (i + 1) * 5_000_000L);
            if (epoch0 > 1) {
                screen.handleClientStreamAck(attacker, epoch0 - 1, 0, wantFlags, 0, t0 + (i + 1) * 5_000_000L);
            }
        }
        assertEquals("Pending-keyframe WANT flood must not bump streamEpoch", epoch0, stream.getStreamEpoch());
        assertEquals(
            "Pending-keyframe WANT flood must not inflate streamEpochCounter",
            counter0,
            screen.getStreamEpochCounterForTest());

        // Deliver & ACK initial keyframe so keyframeRequired becomes false
        ScreenT4Buffer clientBuf = new ScreenT4Buffer(128, 128);
        ScreenT4StreamCodec.FrameReassembler reasm = new ScreenT4StreamCodec.FrameReassembler();
        screen.getBuffer()
            .clear(0x223344);
        pumpUntilIdle(screen, world, 1);
        assertEquals(1, deliverAndAck(screen, attacker, sentByPlayer, clientBuf, reasm, false));
        assertFalse(stream.isKeyframeRequired());

        // First legitimate WANT (epoch0) is honoured immediately!
        long t1 = t0 + 1_000_000_000L;
        screen.handleClientStreamAck(attacker, epoch0, 1, wantFlags, 0, t1);
        int epoch1 = stream.getStreamEpoch();
        assertEquals("First valid WANT must advance epoch immediately", epoch0 + 1, epoch1);
        assertTrue(stream.isKeyframeRequired());

        // Deliver & ACK epoch1 keyframe so keyframeRequired becomes false again (within < 50 ms of t1)
        pumpUntilIdle(screen, world, 1);
        assertEquals(1, deliverAndAck(screen, attacker, sentByPlayer, clientBuf, reasm, false));
        assertFalse(stream.isKeyframeRequired());

        // Flood 50 WANT ACKs within the 250 ms cooldown window -> ALL must be suppressed with ZERO extra encodes!
        List<PacketScreenT4StreamChunk> sentList = sentByPlayer.get(attacker.getUniqueID());
        if (sentList != null) {
            sentList.clear();
        }
        for (int i = 1; i <= 50; i++) {
            long ts = t1 + i * 4_000_000L; // 4 ms .. 200 ms (< 250 ms cooldown)
            int floodEpoch = (i % 3 == 0) ? 0 : ((i % 3 == 1) ? epoch1 : (epoch1 + 5));
            screen.handleClientStreamAck(attacker, floodEpoch, 1, wantFlags, 0, ts);
            world.tick++;
            screen.updateEntity();
            waitAllIdle(stream);
        }
        assertEquals("WANT flood within 250 ms must not bump streamEpoch", epoch1, stream.getStreamEpoch());
        assertEquals(
            "WANT flood within 250 ms must not inflate streamEpochCounter",
            epoch1,
            screen.getStreamEpochCounterForTest());
        assertFalse("Suppressed WANT flood must not set keyframeRequired", stream.isKeyframeRequired());
        assertNullOrEmpty(sentByPlayer.get(attacker.getUniqueID()));

        // After 250 ms cooldown, stale WANT (epoch0 < epoch1) is STILL rejected!
        long t2 = t1 + ScreenT4ClientStream.WANT_KEYFRAME_COOLDOWN_NANOS + 50_000_000L;
        screen.handleClientStreamAck(attacker, epoch0, 1, wantFlags, 0, t2);
        assertEquals("Stale-epoch WANT must be rejected even after cooldown", epoch1, stream.getStreamEpoch());
        assertFalse(stream.isKeyframeRequired());

        // Valid WANT (epoch1) after 250 ms cooldown IS honoured cleanly!
        screen.handleClientStreamAck(attacker, epoch1, 1, wantFlags, 0, t2 + 1_000_000L);
        int epoch2 = stream.getStreamEpoch();
        assertEquals("Valid WANT after cooldown must advance epoch", epoch1 + 1, epoch2);
        assertTrue(stream.isKeyframeRequired());

        // While keyframeRequired == true, after cooldown, a P1 recovery WANT with ackEpoch >= streamEpoch
        // advances the pending keyframe strictly above ackEpoch!
        long t3 = t2 + ScreenT4ClientStream.WANT_KEYFRAME_COOLDOWN_NANOS + 50_000_000L;
        int highClientEpoch = epoch2 + 10;
        screen.handleClientStreamAck(attacker, highClientEpoch, 1, wantFlags, 0, t3);
        assertTrue(
            "P1 recovery WANT with ackEpoch >= streamEpoch must advance pending keyframe above ackEpoch",
            stream.getStreamEpoch() > highClientEpoch);
        assertTrue(screen.getStreamEpochCounterForTest() >= stream.getStreamEpoch());

        // Crafted Integer.MAX_VALUE - 10 WANT on an existing stream (even after cooldown) must NOT inflate counter
        long t4 = t3 + ScreenT4ClientStream.WANT_KEYFRAME_COOLDOWN_NANOS + 50_000_000L;
        int counterBeforeForged = screen.getStreamEpochCounterForTest();
        screen.handleClientStreamAck(attacker, Integer.MAX_VALUE - 10, 1, wantFlags, 0, t4);
        assertEquals(
            "Crafted Integer.MAX_VALUE - 10 WANT must not inflate streamEpochCounter",
            counterBeforeForged,
            screen.getStreamEpochCounterForTest());
    }

    // -------------------------------------------------------------------------
    // 12. P3 Regression: clearLegacyDirtyTiles() Invalidates sentTileHashValid & Refinement
    // -------------------------------------------------------------------------

    @Test
    public void testP3ClearLegacyDirtyTilesInvalidatesSentTileHashValid() {
        ScreenT4Buffer buf = new ScreenT4Buffer(128, 128);
        buf.clear(0x102030);
        // Drain initial dirty tiles so sentTileHashValid[] is populated for all tiles
        ScreenT4Buffer.EncodedBatch initial = buf.encodeDirtyBatch(64, 65536, false, false);
        assertNotNull(initial);
        assertFalse(buf.hasDirtyTiles());

        // Dirty tile (0,0) and restore its original color -> same hash should be skipped via sentTileHashValid[0]
        buf.setPixel(0, 0, 0xFF0000);
        buf.setPixel(0, 0, 0x102030);
        assertTrue(buf.hasDirtyTiles());
        ScreenT4Buffer.EncodedBatch skipped = buf.encodeDirtyBatch(64, 65536, false, false);
        assertNull("Unchanged tile with valid sentTileHashValid must be hash-skipped", skipped);
        assertEquals(1, buf.getLastBatchHashSkippedCount());

        // Populate refinedPendingTiles via lossy Turbo legacy encode on high-entropy tile (0,0)
        for (int y = 0; y < 32; y++) {
            for (int x = 0; x < 32; x++) {
                int r = ((x * 7 + y * 3) & 0xF8) | 0x03;
                int g = ((x * 5 + y * 11) & 0xFC) | 0x01;
                int b = ((x * 13 + y * 2) & 0xF8) | 0x05;
                buf.setPixel(x, y, (r << 16) | (g << 8) | b);
            }
        }
        ScreenT4Buffer.EncodedBatch lossyBatch = buf.encodeDirtyBatch(64, 65536, false, true);
        assertNotNull(lossyBatch);
        assertTrue("Expected pending lossy refinement tile before clearLegacyDirtyTiles", buf.hasRefinementTiles());

        // clearLegacyDirtyTiles() must clear dirtyTiles, refinedPendingTiles, AND invalidate sentTileHashValid!
        buf.clearLegacyDirtyTiles();
        assertFalse(buf.hasDirtyTiles());
        assertFalse("clearLegacyDirtyTiles must clear refinedPendingTiles", buf.hasRefinementTiles());

        // Re-dirty tile (1,0) with its exact existing color 0x102030 -> must NOT be hash-skipped anymore!
        buf.setPixel(32, 0, 0x00FF00);
        buf.setPixel(32, 0, 0x102030);
        ScreenT4Buffer.EncodedBatch afterClear = buf.encodeDirtyBatch(64, 65536, false, false);
        assertNotNull("After clearLegacyDirtyTiles(), sentTileHashValid must be false so tile is re-sent", afterClear);
        assertEquals(0, buf.getLastBatchHashSkippedCount());
    }

    // -------------------------------------------------------------------------
    // Headless Test Helpers
    // -------------------------------------------------------------------------

    private static TestStreamScreen createHeadlessScreen(int w, int h,
        final Map<UUID, List<PacketScreenT4StreamChunk>> streamOut,
        final Map<UUID, List<PacketScreenT4Tile>> legacyOut) throws Exception {
        TestStreamScreen screen = new TestStreamScreen(streamOut, legacyOut);
        screen.xCoord = 0;
        screen.yCoord = 64;
        screen.zCoord = 0;
        screen.setOrientationMeta(BlockScreenT4.META_WALL_SOUTH);
        screen.getBuffer()
            .setResolution(w, h);

        DummyServerWorld world = allocateUninitialized(DummyServerWorld.class);
        world.isRemote = false;
        world.playerEntities = new ArrayList<EntityPlayer>();
        world.tick = 100L;
        screen.setWorldObj(world);

        Field added = TileEntityScreenT4.class.getDeclaredField("addedToNetwork");
        added.setAccessible(true);
        added.setBoolean(screen, true);
        Field checkMb = TileEntityScreenT4.class.getDeclaredField("shouldCheckMultiBlock");
        checkMb.setAccessible(true);
        checkMb.setBoolean(screen, false);
        return screen;
    }

    private static DummyPlayerMP createDummyPlayer(World world, String name, double x, double y, double z)
        throws Exception {
        DummyPlayerMP p = allocateUninitialized(DummyPlayerMP.class);
        p.worldObj = world;
        p.posX = x;
        p.posY = y;
        p.posZ = z;
        p.id = UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8));
        p.name = name;
        return p;
    }

    private static void pumpUntilIdle(TestStreamScreen screen, DummyServerWorld world, int extraTicks)
        throws InterruptedException {
        world.tick++;
        screen.updateEntity();
        waitScreenStreamsIdle(screen);
        for (int i = 0; i < extraTicks; i++) {
            world.tick++;
            screen.updateEntity();
            waitScreenStreamsIdle(screen);
        }
    }

    private static void waitScreenStreamsIdle(TestStreamScreen screen) throws InterruptedException {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (System.nanoTime() < deadline) {
            boolean anyBusy = false;
            if (screen.getWorldObj() != null && screen.getWorldObj().playerEntities != null) {
                for (Object obj : screen.getWorldObj().playerEntities) {
                    if (obj instanceof EntityPlayerMP) {
                        ScreenT4ClientStream st = screen.getClientStreamForTest(((EntityPlayerMP) obj).getUniqueID());
                        if (st != null && st.isEncodingInFlight()) {
                            anyBusy = true;
                            break;
                        }
                    }
                }
            }
            if (!anyBusy) {
                return;
            }
            Thread.sleep(1L);
        }
        throw new AssertionError("Timed out waiting for ScreenT4StreamExecutor to finish encoding");
    }

    private static void waitAllIdle(ScreenT4ClientStream... streams) throws InterruptedException {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (System.nanoTime() < deadline) {
            boolean any = false;
            for (int i = 0; i < streams.length; i++) {
                if (streams[i] != null && streams[i].isEncodingInFlight()) {
                    any = true;
                    break;
                }
            }
            if (!any) {
                return;
            }
            Thread.sleep(1L);
        }
        throw new AssertionError("Timed out waiting for streams to finish encoding");
    }

    private static int deliverAndAck(TestStreamScreen screen, EntityPlayerMP player,
        Map<UUID, List<PacketScreenT4StreamChunk>> sentByPlayer, ScreenT4Buffer clientBuf,
        ScreenT4StreamCodec.FrameReassembler reasm, boolean guiOpen) {
        List<PacketScreenT4StreamChunk> list = sentByPlayer.get(player.getUniqueID());
        if (list == null || list.isEmpty()) {
            return 0;
        }
        List<PacketScreenT4StreamChunk> batch;
        synchronized (list) {
            if (list.isEmpty()) {
                return 0;
            }
            batch = new ArrayList<PacketScreenT4StreamChunk>(list);
            list.clear();
        }
        int applied = 0;
        long now = System.nanoTime();
        for (int i = 0; i < batch.size(); i++) {
            ScreenT4StreamCodec.ReassemblyOutcome out = reasm.onChunk(clientBuf, batch.get(i), now + i);
            if (out.action == ScreenT4StreamCodec.ReassemblyOutcome.ACTION_ACK_FRAME) {
                applied++;
                byte flags = PacketScreenT4StreamAck.FLAG_STREAM_V3;
                if (guiOpen) {
                    flags |= PacketScreenT4StreamAck.FLAG_GUI_OPEN;
                }
                screen.handleClientStreamAck(player, out.streamEpoch, out.frameSeq, flags, 0);
            } else if (out.action == ScreenT4StreamCodec.ReassemblyOutcome.ACTION_WANT_KEYFRAME) {
                byte flags = (byte) (PacketScreenT4StreamAck.FLAG_STREAM_V3
                    | PacketScreenT4StreamAck.FLAG_WANT_KEYFRAME);
                if (guiOpen) {
                    flags |= PacketScreenT4StreamAck.FLAG_GUI_OPEN;
                }
                screen.handleClientStreamAck(player, out.streamEpoch, out.frameSeq, flags, 0);
            }
        }
        return applied;
    }

    private static void assertBuffersExactEqual(ScreenT4Buffer expected, ScreenT4Buffer actual) {
        assertEquals(expected.getWidth(), actual.getWidth());
        assertEquals(expected.getHeight(), actual.getHeight());
        int[] exp = expected.snapshotPixelsForStream(null, null);
        int[] act = actual.snapshotPixelsForStream(null, null);
        for (int i = 0; i < exp.length; i++) {
            if ((exp[i] & 0x00FF_FFFF) != (act[i] & 0x00FF_FFFF)) {
                int y = i / expected.getWidth();
                int x = i - y * expected.getWidth();
                assertEquals(
                    "Pixel mismatch at (" + x + "," + y + ")",
                    Integer.toHexString(exp[i] & 0x00FF_FFFF),
                    Integer.toHexString(act[i] & 0x00FF_FFFF));
            }
        }
    }

    private static int countDifferingPixels(ScreenT4Buffer a, ScreenT4Buffer b) {
        int[] pa = a.snapshotPixelsForStream(null, null);
        int[] pb = b.snapshotPixelsForStream(null, null);
        int diffs = 0;
        for (int i = 0; i < pa.length; i++) {
            if ((pa[i] & 0x00FF_FFFF) != (pb[i] & 0x00FF_FFFF)) {
                diffs++;
            }
        }
        return diffs;
    }

    private static void assertMaxChannelDelta(ScreenT4Buffer a, ScreenT4Buffer b, int maxDelta) {
        int[] pa = a.snapshotPixelsForStream(null, null);
        int[] pb = b.snapshotPixelsForStream(null, null);
        for (int i = 0; i < pa.length; i++) {
            int dr = Math.abs(((pa[i] >>> 16) & 0xFF) - ((pb[i] >>> 16) & 0xFF));
            int dg = Math.abs(((pa[i] >>> 8) & 0xFF) - ((pb[i] >>> 8) & 0xFF));
            int db = Math.abs((pa[i] & 0xFF) - (pb[i] & 0xFF));
            assertTrue("Channel delta exceeded " + maxDelta, dr <= maxDelta && dg <= maxDelta && db <= maxDelta);
        }
    }

    private static void assertNullOrEmpty(List<?> list) {
        assertTrue(list == null || list.isEmpty());
    }

    private static byte[] deflateRaw(byte[] raw) {
        Deflater def = new Deflater(Deflater.BEST_SPEED);
        def.setInput(raw);
        def.finish();
        byte[] buf = new byte[Math.max(4096, raw.length + 1024)];
        int pos = 0;
        while (!def.finished()) {
            int n = def.deflate(buf, pos, buf.length - pos);
            if (n <= 0) {
                break;
            }
            pos += n;
        }
        def.end();
        return Arrays.copyOf(buf, pos);
    }

    private static final class TestStreamScreen extends TileEntityScreenT4 {

        private final Map<UUID, List<PacketScreenT4StreamChunk>> streamOut;
        private final Map<UUID, List<PacketScreenT4Tile>> legacyOut;

        TestStreamScreen(Map<UUID, List<PacketScreenT4StreamChunk>> streamOut,
            Map<UUID, List<PacketScreenT4Tile>> legacyOut) {
            this.streamOut = streamOut;
            this.legacyOut = legacyOut;
        }

        @Override
        public void markDirty() {}

        @Override
        protected void sendStreamChunkToPlayer(PacketScreenT4StreamChunk pkt, EntityPlayerMP player) {
            if (streamOut == null || player == null) {
                return;
            }
            List<PacketScreenT4StreamChunk> list = streamOut.get(player.getUniqueID());
            if (list == null) {
                List<PacketScreenT4StreamChunk> created = Collections
                    .synchronizedList(new ArrayList<PacketScreenT4StreamChunk>());
                List<PacketScreenT4StreamChunk> prev = streamOut.putIfAbsent(player.getUniqueID(), created);
                list = (prev != null) ? prev : created;
            }
            list.add(pkt);
        }

        @Override
        protected void sendTilePacketToPlayer(PacketScreenT4Tile pkt, EntityPlayerMP player) {
            if (legacyOut == null || player == null) {
                return;
            }
            List<PacketScreenT4Tile> list = legacyOut.get(player.getUniqueID());
            if (list == null) {
                List<PacketScreenT4Tile> created = Collections.synchronizedList(new ArrayList<PacketScreenT4Tile>());
                List<PacketScreenT4Tile> prev = legacyOut.putIfAbsent(player.getUniqueID(), created);
                list = (prev != null) ? prev : created;
            }
            list.add(pkt);
        }
    }

    private static final class DummyServerWorld extends World {

        volatile long tick;

        private DummyServerWorld() {
            super(null, null, (WorldProvider) null, null, null);
        }

        @Override
        public long getTotalWorldTime() {
            return tick;
        }

        @Override
        public void markBlockForUpdate(int x, int y, int z) {}

        @Override
        public void markTileEntityChunkModified(int x, int y, int z, TileEntity te) {}

        @Override
        public Block getBlock(int x, int y, int z) {
            return null;
        }

        @Override
        public int getBlockMetadata(int x, int y, int z) {
            return BlockScreenT4.META_WALL_SOUTH;
        }

        @Override
        public void func_147453_f(int x, int y, int z, Block block) {}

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

    private static final class DummyPlayerMP extends EntityPlayerMP {

        UUID id;
        String name;

        private DummyPlayerMP() {
            super(null, null, new GameProfile(UUID.randomUUID(), "StreamTest"), null);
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

    @SuppressWarnings("unchecked")
    private static <T> T allocateUninitialized(Class<T> clazz) throws Exception {
        Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        sun.misc.Unsafe unsafe = (sun.misc.Unsafe) f.get(null);
        return (T) unsafe.allocateInstance(clazz);
    }
}
